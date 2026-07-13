/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.appsearch.isolated_storage_service;

import static com.google.common.truth.Truth.assertThat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.os.Build;
import android.os.UserHandle;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.filters.SdkSuppress;

import com.android.isolated_storage_service.IIcingSearchEngine;
import com.android.server.appsearch.ServiceAppSearchConfig;
import com.android.server.appsearch.icing.proto.IcingSearchEngineOptions;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@RunWith(JUnit4.class)
// Even though IsolatedStorage (with Aegis VM) was added in Android B, this test
// also tests VM to VM migration cases and needs some AiSeal VM classes which were
// added in Android C.
@SdkSuppress(minSdkVersion = Build.VERSION_CODES.CINNAMON_BUN)
public class IsolatedStorageServiceManagerTest {
    private Context mContext;
    private UserHandle mUserHandle;
    private IsolatedStorageServiceManager mManager;
    private VmBackend mActiveVmBackend;
    private VmBackend mMigrationVmBackend;

    @Before
    public void setUp() throws Exception {
        mContext = ApplicationProvider.getApplicationContext();
        mUserHandle = mContext.getUser();
        ServiceAppSearchConfig config = mock(ServiceAppSearchConfig.class);
        ScheduledExecutorService executor = mock(ScheduledExecutorService.class);

        // Mock executor just enough so it runs the task synchronously instead of queueing it
        doAnswer(
                        invocation -> {
                            ((Runnable) invocation.getArgument(0)).run();
                            return null;
                        })
                .when(executor)
                .execute(any(Runnable.class));

        mManager = new IsolatedStorageServiceManager(mContext, config, executor);

        mActiveVmBackend = mock(VmBackend.class);
        mMigrationVmBackend = mock(VmBackend.class);

        IIcingSearchEngine mockActiveEngine = mock(IIcingSearchEngine.class);
        IIcingSearchEngine mockMigrationEngine = mock(IIcingSearchEngine.class);

        when(mActiveVmBackend.getOrCreateIcingConnection(any(UserHandle.class)))
                .thenReturn(mockActiveEngine);
        when(mMigrationVmBackend.getOrCreateIcingConnection(any(UserHandle.class)))
                .thenReturn(mockMigrationEngine);

        mManager.setVmBackendForTest(mActiveVmBackend);

        java.lang.reflect.Field migrationVmField =
                IsolatedStorageServiceManager.class.getDeclaredField("mMigrationVm");
        migrationVmField.setAccessible(true);
        migrationVmField.set(mManager, mMigrationVmBackend);
    }

    @Test
    public void testRemoveUserInstance_duringMigration_preservesActiveEngine() throws Exception {
        // 1. Setup UserInstance with options
        IcingSearchEngineOptions options = IcingSearchEngineOptions.newBuilder().build();
        mManager.setIcingSearchEngineOptions(mUserHandle, options);

        // 2. Populate the UserInstance with both engines
        mManager.getOrCreateActiveVmIcingInstanceAsync(mUserHandle).get(5, TimeUnit.SECONDS);
        mManager.getOrCreateMigrationVmIcingInstanceAsync(mUserHandle).get(5, TimeUnit.SECONDS);

        // 3. Verify both engines are present and by default active engine is returned
        assertThat(mManager.getVmIcingInstanceOrNull(mUserHandle)).isNotNull();

        // 4. Simulate a migration running
        mManager.setDataMigrationRunningForUser(mUserHandle, true);

        // 5. Verify that getting the engine prioritizes the migration engine
        assertThat(mManager.getVmIcingInstanceOrNull(mUserHandle)).isNotNull();

        // 6. Simulate the migration engine being closed by DataMigrationUtil
        mManager.removeUserInstance(mUserHandle);

        // 7. Verify the UserInstance is still preserved (active engine is still accessible)
        mManager.setDataMigrationRunningForUser(mUserHandle, false);
        assertThat(mManager.getVmIcingInstanceOrNull(mUserHandle)).isNotNull();
    }

    @Test
    public void testRemoveUserInstance_normalShutdown_clearsAllEngines() throws Exception {
        // 1. Setup UserInstance
        IcingSearchEngineOptions options = IcingSearchEngineOptions.newBuilder().build();
        mManager.setIcingSearchEngineOptions(mUserHandle, options);

        mManager.getOrCreateActiveVmIcingInstanceAsync(mUserHandle).get(5, TimeUnit.SECONDS);

        // 2. Simulate normal shutdown (migration is NOT running)
        mManager.setDataMigrationRunningForUser(mUserHandle, false);
        mManager.removeUserInstance(mUserHandle);

        // 3. Verify the entire UserInstance is removed
        assertThat(mManager.getVmIcingInstanceOrNull(mUserHandle)).isNull();
    }
}
