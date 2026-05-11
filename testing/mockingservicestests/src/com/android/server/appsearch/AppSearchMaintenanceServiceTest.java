/*
 * Copyright (C) 2024 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.appsearch;

import static android.Manifest.permission.RECEIVE_BOOT_COMPLETED;

import static com.android.server.appsearch.AppSearchMaintenanceService.MIN_APPSEARCH_MAINTENANCE_JOB_ID;
import static com.android.server.appsearch.AppSearchMaintenanceService.MIN_MAINTAIN_ANN_INDEX_JOB_ID;

import static com.google.common.truth.Truth.assertThat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import android.annotation.Nullable;
import android.app.UiAutomation;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.CancellationSignal;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;

import com.android.dx.mockito.inline.extended.ExtendedMockito;
import com.android.server.LocalManagerRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.MockitoAnnotations;
import org.mockito.MockitoSession;

public class AppSearchMaintenanceServiceTest {
    private static final int DEFAULT_USER_ID = 0;

    private Context mContext = ApplicationProvider.getApplicationContext();
    private Context mContextWrapper;
    private AppSearchMaintenanceService mAppSearchMaintenanceService;
    private MockitoSession session;
    @Mock
    private JobScheduler mockJobScheduler;

    @Before
    public void setUp() {
        MockitoAnnotations.initMocks(this);
        mContextWrapper = new ContextWrapper(mContext) {
            @Override
            @Nullable
            public Object getSystemService(String name) {
                if (Context.JOB_SCHEDULER_SERVICE.equals(name)) {
                    return mockJobScheduler;
                }
                return getSystemService(name);
            }
        };
        mAppSearchMaintenanceService = spy(new AppSearchMaintenanceService());
        doNothing().when(mAppSearchMaintenanceService).jobFinished(any(), anyBoolean());
        session = ExtendedMockito.mockitoSession().
                mockStatic(LocalManagerRegistry.class).
                startMocking();
    }

    @After
    public void tearDown() {
        session.finishMocking();
    }

    @Test
    public void testScheduleFullPersistJob() {
        UiAutomation uiAutomation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        long intervalMillis = 37 * 60 * 1000; // 37 Min
        try {
            uiAutomation.adoptShellPermissionIdentity(RECEIVE_BOOT_COMPLETED);
            AppSearchMaintenanceService.scheduleFullyPersistJob(mContext, /*userId=*/123,
                    intervalMillis);
        } finally {
            uiAutomation.dropShellPermissionIdentity();
        }

        int jobId = MIN_APPSEARCH_MAINTENANCE_JOB_ID + 123;
        JobInfo jobInfo = mContext.getSystemService(JobScheduler.class).getPendingJob(jobId);
        assertThat(jobInfo).isNotNull();
        assertThat(jobInfo.isRequireBatteryNotLow()).isTrue();
        assertThat(jobInfo.isRequireDeviceIdle()).isTrue();
        assertThat(jobInfo.isPersisted()).isTrue();
        assertThat(jobInfo.isPeriodic()).isTrue();
        assertThat(jobInfo.getIntervalMillis()).isEqualTo(intervalMillis);

        int userId = jobInfo.getExtras().getInt("user_id", /*defaultValue=*/ -1);
        assertThat(userId).isEqualTo(123);
    }

    @Test
    public void testScheduleMaintainAnnIndexJob() {
        UiAutomation uiAutomation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        long delayMillis = 10 * 60 * 1000; // 10 Min
        try {
            uiAutomation.adoptShellPermissionIdentity(RECEIVE_BOOT_COMPLETED);
            AppSearchMaintenanceService.scheduleMaintainAnnIndexJob(mContext, /*userId=*/123,
                    delayMillis);
        } finally {
            uiAutomation.dropShellPermissionIdentity();
        }

        int jobId = MIN_MAINTAIN_ANN_INDEX_JOB_ID + 123;
        JobInfo jobInfo = mContext.getSystemService(JobScheduler.class).getPendingJob(jobId);
        assertThat(jobInfo).isNotNull();
        assertThat(jobInfo.isRequireCharging()).isTrue();
        assertThat(jobInfo.isRequireDeviceIdle()).isTrue();
        assertThat(jobInfo.isPersisted()).isTrue();
        assertThat(jobInfo.isPeriodic()).isFalse();
        assertThat(jobInfo.getMinLatencyMillis()).isEqualTo(delayMillis);

        int userId = jobInfo.getExtras().getInt("user_id", /*defaultValue=*/ -1);
        assertThat(userId).isEqualTo(123);
    }

    @Test
    public void testScheduleMaintainAnnIndexJob_doesNotScheduleIfAlreadyPending() {
        UiAutomation uiAutomation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        long firstDelayMillis = 10 * 60 * 1000; // 10 Min
        long secondDelayMillis = 20 * 60 * 1000; // 20 Min
        try {
            uiAutomation.adoptShellPermissionIdentity(RECEIVE_BOOT_COMPLETED);
            AppSearchMaintenanceService.scheduleMaintainAnnIndexJob(mContext, /*userId=*/123,
                    firstDelayMillis);

            // Attempt to schedule it again with a different delay
            AppSearchMaintenanceService.scheduleMaintainAnnIndexJob(mContext, /*userId=*/123,
                    secondDelayMillis);
        } finally {
            uiAutomation.dropShellPermissionIdentity();
        }

        int jobId = MIN_MAINTAIN_ANN_INDEX_JOB_ID + 123;
        JobInfo jobInfo = mContext.getSystemService(JobScheduler.class).getPendingJob(jobId);
        assertThat(jobInfo).isNotNull();
        // The latency should remain as the first delay because the second schedule call should
        // have been ignored
        assertThat(jobInfo.getMinLatencyMillis()).isEqualTo(firstDelayMillis);
    }

    @Test
    public void testDoFullPersistForUser_withInitializedLocalService_isSuccessful() {
        ExtendedMockito.doReturn(Mockito.mock(AppSearchManagerService.LocalService.class))
                .when(() -> LocalManagerRegistry.getManager(
                        AppSearchManagerService.LocalService.class));
        assertThat(mAppSearchMaintenanceService
                .doFullyPersistJobForUser(mContextWrapper, Mockito.mock(JobParameters.class), 0,
                        new CancellationSignal()))
                .isTrue();
    }

    @Test
    public void testDoMaintainAnnIndexJobForUser_withInitializedLocalService_isSuccessful() {
        AppSearchManagerService.LocalService mockLocalService =
                Mockito.mock(AppSearchManagerService.LocalService.class);
        Mockito.doReturn(true).when(mockLocalService).doMaintainAnnIndexForUser(Mockito.anyInt());
        ExtendedMockito.doReturn(mockLocalService)
                .when(() -> LocalManagerRegistry.getManager(
                        AppSearchManagerService.LocalService.class));
        assertThat(mAppSearchMaintenanceService
                .doMaintainAnnIndexJobForUser(mContextWrapper, Mockito.mock(JobParameters.class), 0,
                        new CancellationSignal()))
                .isTrue();
    }

    @Test
    public void testDoFullPersistForUser_withUninitializedLocalService_failsGracefully() {
        ExtendedMockito.doReturn(null)
                .when(() -> LocalManagerRegistry.getManager(
                        AppSearchManagerService.LocalService.class));
        assertThat(mAppSearchMaintenanceService
                .doFullyPersistJobForUser(mContextWrapper, Mockito.mock(JobParameters.class), 0,
                        new CancellationSignal()))
                .isFalse();
    }

    @Test
    public void testDoMaintainAnnIndexJobForUser_withUninitializedLocalService_failsGracefully() {
        ExtendedMockito.doReturn(null)
                .when(() -> LocalManagerRegistry.getManager(
                        AppSearchManagerService.LocalService.class));
        assertThat(mAppSearchMaintenanceService
                .doMaintainAnnIndexJobForUser(mContextWrapper, Mockito.mock(JobParameters.class), 0,
                        new CancellationSignal()))
                .isFalse();
    }

    @Test
    public void testDoFullPersistForUser_onEncounteringException_failsGracefully()
            throws Exception {
        AppSearchManagerService.LocalService mockService = Mockito.mock(
                AppSearchManagerService.LocalService.class);
        doThrow(RuntimeException.class).when(mockService).doFullyPersistForUser(anyInt());
        ExtendedMockito.doReturn(mockService)
                .when(() -> LocalManagerRegistry.getManager(
                        AppSearchManagerService.LocalService.class));

        assertThat(mAppSearchMaintenanceService
                .doFullyPersistJobForUser(mContextWrapper, Mockito.mock(JobParameters.class), 0,
                        new CancellationSignal()))
                .isFalse();
    }

    @Test
    public void testDoMaintainAnnIndexJobForUser_onEncounteringException_failsGracefully()
            throws Exception {
        AppSearchManagerService.LocalService mockService = Mockito.mock(
                AppSearchManagerService.LocalService.class);
        doThrow(RuntimeException.class).when(mockService).doMaintainAnnIndexForUser(anyInt());
        ExtendedMockito.doReturn(mockService)
                .when(() -> LocalManagerRegistry.getManager(
                        AppSearchManagerService.LocalService.class));

        assertThat(mAppSearchMaintenanceService
                .doMaintainAnnIndexJobForUser(mContextWrapper, Mockito.mock(JobParameters.class), 0,
                        new CancellationSignal()))
                .isFalse();
    }

    @Test
    public void testDoFullPersistForUser_checkPendingJobIfNotInitialized() {
        ExtendedMockito.doReturn(null)
                .when(() -> LocalManagerRegistry.getManager(
                        AppSearchManagerService.LocalService.class));

        mAppSearchMaintenanceService.doFullyPersistJobForUser(
                mContextWrapper, Mockito.mock(JobParameters.class), /*userId=*/123,
                new CancellationSignal());

        // The server is not initialized, we should check and cancel any pending job. There will
        // be a getPendingJob call to the job scheduler only. Since we haven't scheduled any job.
        verify(mockJobScheduler).getPendingJob(MIN_APPSEARCH_MAINTENANCE_JOB_ID + 123);
    }

    @Test
    public void testDoMaintainAnnIndexJobForUser_checkPendingJobIfNotInitialized() {
        ExtendedMockito.doReturn(null)
                .when(() -> LocalManagerRegistry.getManager(
                        AppSearchManagerService.LocalService.class));

        mAppSearchMaintenanceService.doMaintainAnnIndexJobForUser(
                mContextWrapper, Mockito.mock(JobParameters.class), /*userId=*/123,
                new CancellationSignal());

        verify(mockJobScheduler).getPendingJob(MIN_MAINTAIN_ANN_INDEX_JOB_ID + 123);
    }

    @Test
    public void testCancelPendingFullPersistJob_succeeds() {
        UiAutomation uiAutomation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        try {
            uiAutomation.adoptShellPermissionIdentity(RECEIVE_BOOT_COMPLETED);
            AppSearchMaintenanceService.scheduleFullyPersistJob(mContext, DEFAULT_USER_ID,
                    /*intervalMillis=*/456L);
        } finally {
            uiAutomation.dropShellPermissionIdentity();
        }
        int jobId = MIN_APPSEARCH_MAINTENANCE_JOB_ID + DEFAULT_USER_ID;
        JobInfo jobInfo = mContext.getSystemService(JobScheduler.class).getPendingJob(jobId);
        assertThat(jobInfo).isNotNull();

        AppSearchMaintenanceService.cancelFullyPersistJobIfScheduled(mContext, DEFAULT_USER_ID);

        jobInfo = mContext.getSystemService(JobScheduler.class).getPendingJob(jobId);
        assertThat(jobInfo).isNull();
    }

    @Test
    public void testCancelPendingMaintainAnnIndexJob_succeeds() {
        UiAutomation uiAutomation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        try {
            uiAutomation.adoptShellPermissionIdentity(RECEIVE_BOOT_COMPLETED);
            AppSearchMaintenanceService.scheduleMaintainAnnIndexJob(mContext, DEFAULT_USER_ID,
                    /*delayMillis=*/456L);
        } finally {
            uiAutomation.dropShellPermissionIdentity();
        }
        int jobId = MIN_MAINTAIN_ANN_INDEX_JOB_ID + DEFAULT_USER_ID;
        JobInfo jobInfo = mContext.getSystemService(JobScheduler.class).getPendingJob(jobId);
        assertThat(jobInfo).isNotNull();

        AppSearchMaintenanceService.cancelMaintainAnnIndexJobIfScheduled(mContext, DEFAULT_USER_ID);

        jobInfo = mContext.getSystemService(JobScheduler.class).getPendingJob(jobId);
        assertThat(jobInfo).isNull();
    }

    @Test
    public void testOnStartJob_routesToFullyPersistJob() {
        JobParameters mockParams = Mockito.mock(JobParameters.class);
        android.os.PersistableBundle extras = new android.os.PersistableBundle();
        extras.putInt("user_id", 123);
        Mockito.when(mockParams.getExtras()).thenReturn(extras);
        Mockito.when(mockParams.getJobId()).thenReturn(MIN_APPSEARCH_MAINTENANCE_JOB_ID + 123);

        ExtendedMockito.doReturn(true).when(mAppSearchMaintenanceService)
                .doFullyPersistJobForUser(any(), any(), anyInt(), any());

        mAppSearchMaintenanceService.onStartJob(mockParams);

        verify(mAppSearchMaintenanceService, Mockito.timeout(1000)).doFullyPersistJobForUser(
                any(), any(), Mockito.eq(123), any());
    }

    @Test
    public void testOnStartJob_routesToMaintainAnnIndexJob() {
        JobParameters mockParams = Mockito.mock(JobParameters.class);
        android.os.PersistableBundle extras = new android.os.PersistableBundle();
        extras.putInt("user_id", 123);
        Mockito.when(mockParams.getExtras()).thenReturn(extras);
        Mockito.when(mockParams.getJobId()).thenReturn(MIN_MAINTAIN_ANN_INDEX_JOB_ID + 123);

        ExtendedMockito.doReturn(true).when(mAppSearchMaintenanceService)
                .doMaintainAnnIndexJobForUser(any(), any(), anyInt(), any());

        mAppSearchMaintenanceService.onStartJob(mockParams);

        verify(mAppSearchMaintenanceService, Mockito.timeout(1000)).doMaintainAnnIndexJobForUser(
                any(), any(), Mockito.eq(123), any());
    }

    @Test
    public void test_onStartJob_handlesExceptionGracefully() {
        mAppSearchMaintenanceService.onStartJob(null);
    }

    @Test
    public void test_onStopJob_handlesExceptionGracefully() {
        mAppSearchMaintenanceService.onStopJob(null);
    }
}
