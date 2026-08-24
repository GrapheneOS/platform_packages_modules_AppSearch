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

package com.android.server.appsearch.indexer;

import static com.android.server.appsearch.indexer.FrameworkIndexerMaintenanceService.EXTRA_USER_ID;
import static com.android.server.appsearch.indexer.FrameworkIndexerMaintenanceService.INDEXER_TYPE;
import static com.android.server.appsearch.indexer.IndexerJobHandler.APPS_INDEXER;
import static com.android.server.appsearch.indexer.IndexerJobHandler.APP_OPEN_EVENT_INDEXER;
import static com.android.server.appsearch.indexer.IndexerJobHandler.CONTACTS_INDEXER;

import static com.google.common.truth.Truth.assertThat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.app.appsearch.testutil.AppSearchTestUtils;
import android.app.job.JobParameters;
import android.os.PersistableBundle;
import android.os.UserHandle;
import android.platform.test.annotations.RequiresFlagsDisabled;
import android.platform.test.annotations.RequiresFlagsEnabled;

import com.android.appsearch.flags.Flags;
import com.android.dx.mockito.inline.extended.ExtendedMockito;
import com.android.server.LocalManagerRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.mockito.ArgumentCaptor;
import org.mockito.MockitoAnnotations;
import org.mockito.MockitoSession;

public class FrameworkIndexerMaintenanceServiceTest {
    private static final int SECONDARY_USER_ID = 10;
    private static final int PRIMARY_USER_ID = 0;

    @Rule public final RuleChain mRuleChain = AppSearchTestUtils.createCommonTestRules();

    private FrameworkIndexerMaintenanceService mService;
    private MockitoSession mSession;
    private AutoCloseable mCloseable;

    @Before
    public void setUp() {
        mCloseable = MockitoAnnotations.openMocks(this);
        mService = spy(new FrameworkIndexerMaintenanceService());
        doNothing().when(mService).jobFinished(any(), anyBoolean());
        mSession =
                ExtendedMockito.mockitoSession()
                        .mockStatic(LocalManagerRegistry.class)
                        .startMocking();
    }

    @After
    public void tearDown() throws Exception {
        mSession.finishMocking();
        if (mCloseable != null) {
            mCloseable.close();
        }
    }

    @Test
    public void testOnStartJob_primaryUser_dispatchesToCorrectUserHandle() {
        JobParameters params = mock(JobParameters.class);
        PersistableBundle extras = new PersistableBundle();
        extras.putInt(EXTRA_USER_ID, PRIMARY_USER_ID);
        extras.putInt(INDEXER_TYPE, APPS_INDEXER);
        when(params.getExtras()).thenReturn(extras);

        Class<? extends IndexerLocalService> localServiceClass =
                FrameworkIndexerMaintenanceConfig.getConfigForIndexer(APPS_INDEXER)
                        .getLocalService();
        IndexerLocalService mockLocalService = mock(localServiceClass);
        ExtendedMockito.doReturn(mockLocalService)
                .when(() -> LocalManagerRegistry.getManager(localServiceClass));

        mService.onStartJob(params);

        ArgumentCaptor<UserHandle> userHandleCaptor = ArgumentCaptor.forClass(UserHandle.class);
        verify(mockLocalService, timeout(5000)).doUpdateForUser(userHandleCaptor.capture(), any());
        assertThat(userHandleCaptor.getValue()).isEqualTo(UserHandle.of(PRIMARY_USER_ID));
    }

    @Test
    @RequiresFlagsEnabled(Flags.FLAG_ENABLE_INDEXER_MAINTENANCE_USER_ID_FIX)
    public void testOnStartJob_appsIndexer_flagEnabled_dispatchesToSecondaryUser() {
        JobParameters params = mock(JobParameters.class);
        PersistableBundle extras = new PersistableBundle();
        extras.putInt(EXTRA_USER_ID, SECONDARY_USER_ID);
        extras.putInt(INDEXER_TYPE, APPS_INDEXER);
        when(params.getExtras()).thenReturn(extras);

        Class<? extends IndexerLocalService> localServiceClass =
                FrameworkIndexerMaintenanceConfig.getConfigForIndexer(APPS_INDEXER)
                        .getLocalService();
        IndexerLocalService mockLocalService = mock(localServiceClass);
        ExtendedMockito.doReturn(mockLocalService)
                .when(() -> LocalManagerRegistry.getManager(localServiceClass));

        mService.onStartJob(params);

        ArgumentCaptor<UserHandle> userHandleCaptor = ArgumentCaptor.forClass(UserHandle.class);
        verify(mockLocalService, timeout(5000)).doUpdateForUser(userHandleCaptor.capture(), any());
        assertThat(userHandleCaptor.getValue()).isEqualTo(UserHandle.of(SECONDARY_USER_ID));
    }

    @Test
    @RequiresFlagsDisabled(Flags.FLAG_ENABLE_INDEXER_MAINTENANCE_USER_ID_FIX)
    public void testOnStartJob_appsIndexer_flagDisabled_dispatchesToPrimaryUser() {
        JobParameters params = mock(JobParameters.class);
        PersistableBundle extras = new PersistableBundle();
        extras.putInt(EXTRA_USER_ID, SECONDARY_USER_ID);
        extras.putInt(INDEXER_TYPE, APPS_INDEXER);
        when(params.getExtras()).thenReturn(extras);

        Class<? extends IndexerLocalService> localServiceClass =
                FrameworkIndexerMaintenanceConfig.getConfigForIndexer(APPS_INDEXER)
                        .getLocalService();
        IndexerLocalService mockLocalService = mock(localServiceClass);
        ExtendedMockito.doReturn(mockLocalService)
                .when(() -> LocalManagerRegistry.getManager(localServiceClass));

        mService.onStartJob(params);

        ArgumentCaptor<UserHandle> userHandleCaptor = ArgumentCaptor.forClass(UserHandle.class);
        verify(mockLocalService, timeout(5000)).doUpdateForUser(userHandleCaptor.capture(), any());
        assertThat(userHandleCaptor.getValue()).isEqualTo(UserHandle.of(PRIMARY_USER_ID));
    }

    @Test
    @RequiresFlagsEnabled(Flags.FLAG_ENABLE_INDEXER_MAINTENANCE_USER_ID_FIX)
    public void testOnStartJob_contactsIndexer_flagEnabled_dispatchesToSecondaryUser() {
        JobParameters params = mock(JobParameters.class);
        PersistableBundle extras = new PersistableBundle();
        extras.putInt(EXTRA_USER_ID, SECONDARY_USER_ID);
        extras.putInt(INDEXER_TYPE, CONTACTS_INDEXER);
        when(params.getExtras()).thenReturn(extras);

        Class<? extends IndexerLocalService> localServiceClass =
                FrameworkIndexerMaintenanceConfig.getConfigForIndexer(CONTACTS_INDEXER)
                        .getLocalService();
        IndexerLocalService mockLocalService = mock(localServiceClass);
        ExtendedMockito.doReturn(mockLocalService)
                .when(() -> LocalManagerRegistry.getManager(localServiceClass));

        mService.onStartJob(params);

        ArgumentCaptor<UserHandle> userHandleCaptor = ArgumentCaptor.forClass(UserHandle.class);
        verify(mockLocalService, timeout(5000)).doUpdateForUser(userHandleCaptor.capture(), any());
        assertThat(userHandleCaptor.getValue()).isEqualTo(UserHandle.of(SECONDARY_USER_ID));
    }

    @Test
    @RequiresFlagsDisabled(Flags.FLAG_ENABLE_INDEXER_MAINTENANCE_USER_ID_FIX)
    public void testOnStartJob_contactsIndexer_flagDisabled_dispatchesToPrimaryUser() {
        JobParameters params = mock(JobParameters.class);
        PersistableBundle extras = new PersistableBundle();
        extras.putInt(EXTRA_USER_ID, SECONDARY_USER_ID);
        extras.putInt(INDEXER_TYPE, CONTACTS_INDEXER);
        when(params.getExtras()).thenReturn(extras);

        Class<? extends IndexerLocalService> localServiceClass =
                FrameworkIndexerMaintenanceConfig.getConfigForIndexer(CONTACTS_INDEXER)
                        .getLocalService();
        IndexerLocalService mockLocalService = mock(localServiceClass);
        ExtendedMockito.doReturn(mockLocalService)
                .when(() -> LocalManagerRegistry.getManager(localServiceClass));

        mService.onStartJob(params);

        ArgumentCaptor<UserHandle> userHandleCaptor = ArgumentCaptor.forClass(UserHandle.class);
        verify(mockLocalService, timeout(5000)).doUpdateForUser(userHandleCaptor.capture(), any());
        assertThat(userHandleCaptor.getValue()).isEqualTo(UserHandle.of(PRIMARY_USER_ID));
    }

    @Test
    @RequiresFlagsEnabled(Flags.FLAG_ENABLE_INDEXER_MAINTENANCE_USER_ID_FIX)
    public void testOnStartJob_appOpenEventIndexer_flagEnabled_dispatchesToSecondaryUser() {
        JobParameters params = mock(JobParameters.class);
        PersistableBundle extras = new PersistableBundle();
        extras.putInt(EXTRA_USER_ID, SECONDARY_USER_ID);
        extras.putInt(INDEXER_TYPE, APP_OPEN_EVENT_INDEXER);
        when(params.getExtras()).thenReturn(extras);

        Class<? extends IndexerLocalService> localServiceClass =
                FrameworkIndexerMaintenanceConfig.getConfigForIndexer(APP_OPEN_EVENT_INDEXER)
                        .getLocalService();
        IndexerLocalService mockLocalService = mock(localServiceClass);
        ExtendedMockito.doReturn(mockLocalService)
                .when(() -> LocalManagerRegistry.getManager(localServiceClass));

        mService.onStartJob(params);

        ArgumentCaptor<UserHandle> userHandleCaptor = ArgumentCaptor.forClass(UserHandle.class);
        verify(mockLocalService, timeout(5000)).doUpdateForUser(userHandleCaptor.capture(), any());
        assertThat(userHandleCaptor.getValue()).isEqualTo(UserHandle.of(SECONDARY_USER_ID));
    }

    @Test
    @RequiresFlagsDisabled(Flags.FLAG_ENABLE_INDEXER_MAINTENANCE_USER_ID_FIX)
    public void testOnStartJob_appOpenEventIndexer_flagDisabled_dispatchesToPrimaryUser() {
        JobParameters params = mock(JobParameters.class);
        PersistableBundle extras = new PersistableBundle();
        extras.putInt(EXTRA_USER_ID, SECONDARY_USER_ID);
        extras.putInt(INDEXER_TYPE, APP_OPEN_EVENT_INDEXER);
        when(params.getExtras()).thenReturn(extras);

        Class<? extends IndexerLocalService> localServiceClass =
                FrameworkIndexerMaintenanceConfig.getConfigForIndexer(APP_OPEN_EVENT_INDEXER)
                        .getLocalService();
        IndexerLocalService mockLocalService = mock(localServiceClass);
        ExtendedMockito.doReturn(mockLocalService)
                .when(() -> LocalManagerRegistry.getManager(localServiceClass));

        mService.onStartJob(params);

        ArgumentCaptor<UserHandle> userHandleCaptor = ArgumentCaptor.forClass(UserHandle.class);
        verify(mockLocalService, timeout(5000)).doUpdateForUser(userHandleCaptor.capture(), any());
        assertThat(userHandleCaptor.getValue()).isEqualTo(UserHandle.of(PRIMARY_USER_ID));
    }

    @Test
    @RequiresFlagsEnabled(Flags.FLAG_ENABLE_INDEXER_MAINTENANCE_USER_ID_FIX)
    public void testOnStopJob_secondaryUser_flagEnabled_doesNotAffectPrimaryUser() {
        JobParameters primaryParams = mock(JobParameters.class);
        PersistableBundle primaryExtras = new PersistableBundle();
        primaryExtras.putInt(EXTRA_USER_ID, PRIMARY_USER_ID);
        primaryExtras.putInt(INDEXER_TYPE, APPS_INDEXER);
        when(primaryParams.getExtras()).thenReturn(primaryExtras);

        JobParameters secondaryParams = mock(JobParameters.class);
        PersistableBundle secondaryExtras = new PersistableBundle();
        secondaryExtras.putInt(EXTRA_USER_ID, SECONDARY_USER_ID);
        secondaryExtras.putInt(INDEXER_TYPE, APPS_INDEXER);
        when(secondaryParams.getExtras()).thenReturn(secondaryExtras);

        // Start jobs for both primary and secondary users
        mService.onStartJob(primaryParams);
        mService.onStartJob(secondaryParams);

        // Stop job for secondary user
        boolean secondaryStopped = mService.onStopJob(secondaryParams);
        assertThat(secondaryStopped).isTrue();

        // Verify primary user's job can still be stopped independently
        boolean primaryStopped = mService.onStopJob(primaryParams);
        assertThat(primaryStopped).isTrue();
    }

    @Test
    @RequiresFlagsDisabled(Flags.FLAG_ENABLE_INDEXER_MAINTENANCE_USER_ID_FIX)
    public void testOnStopJob_secondaryUser_flagDisabled_cancelsPrimaryUser() {
        JobParameters primaryParams = mock(JobParameters.class);
        PersistableBundle primaryExtras = new PersistableBundle();
        primaryExtras.putInt(EXTRA_USER_ID, PRIMARY_USER_ID);
        primaryExtras.putInt(INDEXER_TYPE, APPS_INDEXER);
        when(primaryParams.getExtras()).thenReturn(primaryExtras);

        JobParameters secondaryParams = mock(JobParameters.class);
        PersistableBundle secondaryExtras = new PersistableBundle();
        secondaryExtras.putInt(EXTRA_USER_ID, SECONDARY_USER_ID);
        secondaryExtras.putInt(INDEXER_TYPE, APPS_INDEXER);
        when(secondaryParams.getExtras()).thenReturn(secondaryExtras);

        // Start jobs for both primary and secondary users
        mService.onStartJob(primaryParams);
        mService.onStartJob(secondaryParams);

        // Stop job for secondary user (which removed User 0's entry)
        boolean secondaryStopped = mService.onStopJob(secondaryParams);
        assertThat(secondaryStopped).isTrue();

        // Stopping primary user returns false because secondary user consumed the signal
        boolean primaryStopped = mService.onStopJob(primaryParams);
        assertThat(primaryStopped).isFalse();
    }

    @Test
    public void testOnStartJob_missingUserId_returnsFalse() {
        JobParameters params = mock(JobParameters.class);
        PersistableBundle extras = new PersistableBundle();
        // EXTRA_USER_ID is not provided
        extras.putInt(INDEXER_TYPE, APPS_INDEXER);
        when(params.getExtras()).thenReturn(extras);

        boolean started = mService.onStartJob(params);
        assertThat(started).isFalse();
    }
}
