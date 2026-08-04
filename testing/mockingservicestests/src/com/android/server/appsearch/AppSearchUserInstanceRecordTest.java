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

package com.android.server.appsearch;

import static com.google.common.truth.Truth.assertThat;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.app.appsearch.AppSearchResult;
import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

@RunWith(AndroidJUnit4.class)
public class AppSearchUserInstanceRecordTest {

    private ServiceAppSearchConfig mMockConfig;

    @Before
    public void setUp() {
        mMockConfig = mock(ServiceAppSearchConfig.class);
        when(mMockConfig.getUserInstanceCreationMaxBackoffMillis())
                .thenReturn(TimeUnit.HOURS.toMillis(24));
        when(mMockConfig.getUserInstanceCreationBackoffMultiplier()).thenReturn(1L);
        when(mMockConfig.getUserInstanceCreationBackoffBase()).thenReturn(2);
    }

    @Test
    public void testShouldRetry_zeroFailures_returnsTrue() {
        CompletableFuture<AppSearchUserInstance> future = new CompletableFuture<>();
        AppSearchUserInstanceRecord record = new AppSearchUserInstanceRecord(future);

        assertThat(record.shouldRetry(SystemClock.elapsedRealtime(), mMockConfig)).isTrue();
    }

    @Test
    public void testShouldRetry_backoffNotExpired_returnsFalse() {
        CompletableFuture<AppSearchUserInstance> future = new CompletableFuture<>();
        AppSearchUserInstanceRecord record = new AppSearchUserInstanceRecord(future);
        record.reportFailure(new Exception("error"));
        long failureTime = record.getLastAttemptTimestampMillis();
        // 1 failure -> backoff is 2^1 - 1 = 1ms. So at failureTime, backoff is not expired.
        assertThat(record.shouldRetry(failureTime, mMockConfig)).isFalse();
    }

    @Test
    public void testShouldRetry_atBoundary_returnsFalse() {
        CompletableFuture<AppSearchUserInstance> future = new CompletableFuture<>();
        AppSearchUserInstanceRecord record = new AppSearchUserInstanceRecord(future);
        record.reportFailure(new Exception("error"));
        long failureTime = record.getLastAttemptTimestampMillis();

        // 1 failure -> backoff is 1ms. At boundary (failureTime + 1), it should still return false.
        assertThat(record.shouldRetry(failureTime + 1, mMockConfig)).isFalse();
    }

    @Test
    public void testShouldRetry_backoffExpired_returnsTrue() {
        CompletableFuture<AppSearchUserInstance> future = new CompletableFuture<>();
        AppSearchUserInstanceRecord record = new AppSearchUserInstanceRecord(future);
        record.reportFailure(new Exception("error"));
        long failureTime = record.getLastAttemptTimestampMillis();
        // 1 failure -> backoff is 2^1 - 1 = 1ms. So failureTime + 2 is after the backoff expires.
        assertThat(record.shouldRetry(failureTime + 2, mMockConfig)).isTrue();
    }

    @Test
    public void testShouldRetry_exponentialBackoff() {
        CompletableFuture<AppSearchUserInstance> future = new CompletableFuture<>();

        // 2 failures -> backoff is 2^2 - 1 = 3ms
        AppSearchUserInstanceRecord record2 = new AppSearchUserInstanceRecord(future);
        record2.reportFailure(new Exception("error"));
        record2.update(new CompletableFuture<>());
        record2.reportFailure(new Exception("error"));

        long failureTime2 = record2.getLastAttemptTimestampMillis();
        assertThat(record2.shouldRetry(failureTime2 + 2, mMockConfig)).isFalse();
        // Boundary check: at exactly 3ms, shouldRetry is still false due to strict >.
        assertThat(record2.shouldRetry(failureTime2 + 3, mMockConfig)).isFalse();
        assertThat(record2.shouldRetry(failureTime2 + 4, mMockConfig)).isTrue();

        // 3 failures -> backoff is 2^3 - 1 = 7ms
        AppSearchUserInstanceRecord record3 = new AppSearchUserInstanceRecord(future);
        record3.reportFailure(new Exception("error"));
        record3.update(new CompletableFuture<>());
        record3.reportFailure(new Exception("error"));
        record3.update(new CompletableFuture<>());
        record3.reportFailure(new Exception("error"));

        long failureTime3 = record3.getLastAttemptTimestampMillis();
        assertThat(record3.shouldRetry(failureTime3 + 6, mMockConfig)).isFalse();
        // Boundary check: at exactly 7ms, shouldRetry is still false due to strict >.
        assertThat(record3.shouldRetry(failureTime3 + 7, mMockConfig)).isFalse();
        assertThat(record3.shouldRetry(failureTime3 + 8, mMockConfig)).isTrue();
    }

    @Test
    public void testShouldRetry_capsAt24Hours() {
        CompletableFuture<AppSearchUserInstance> future = new CompletableFuture<>();
        AppSearchUserInstanceRecord record = new AppSearchUserInstanceRecord(future);
        // 30 failures -> backoff would be 2^30 - 1 = ~298 hours, which should cap at 24 hours.
        for (int i = 0; i < 30; i++) {
            record.update(new CompletableFuture<>());
            record.reportFailure(new Exception("error"));
        }

        long failureTime = record.getLastAttemptTimestampMillis();
        long twentyFourHoursMs = 24 * 60 * 60 * 1000L;
        assertThat(record.shouldRetry(failureTime + twentyFourHoursMs - 1, mMockConfig)).isFalse();
        assertThat(record.shouldRetry(failureTime + twentyFourHoursMs + 1, mMockConfig)).isTrue();
    }

    @Test
    public void testReportFailure_incrementsCountAndSetsStatus() {
        CompletableFuture<AppSearchUserInstance> future = new CompletableFuture<>();
        AppSearchUserInstanceRecord record = new AppSearchUserInstanceRecord(future);

        record.reportFailure(new Exception("test failure"));

        assertThat(record.getConsecutiveFailureCount()).isEqualTo(1);
        assertThat(record.getStatusCode()).isEqualTo(AppSearchResult.RESULT_INTERNAL_ERROR);
        assertThat(record.getErrorMessage()).isEqualTo("test failure");
        assertThat(record.isFailedAndProcessed()).isTrue();
    }

    @Test
    public void testReportFailure_onlyIncrementsOncePerAttempt() {
        CompletableFuture<AppSearchUserInstance> future = new CompletableFuture<>();
        AppSearchUserInstanceRecord record = new AppSearchUserInstanceRecord(future);

        record.reportFailure(new Exception("test failure 1"));
        record.reportFailure(new Exception("test failure 2"));

        assertThat(record.getConsecutiveFailureCount()).isEqualTo(1);
        assertThat(record.getErrorMessage()).isEqualTo("test failure 1");
    }

    @Test
    public void testUpdate_resetsState() {
        CompletableFuture<AppSearchUserInstance> future1 = new CompletableFuture<>();
        CompletableFuture<AppSearchUserInstance> future2 = new CompletableFuture<>();
        AppSearchUserInstanceRecord record = new AppSearchUserInstanceRecord(future1);
        for (int i = 0; i < 5; i++) {
            record.reportFailure(new Exception("error"));
            if (i < 4) {
                record.update(new CompletableFuture<>());
            }
        }

        record.update(future2);

        assertThat(record.getOriginalFuture()).isSameInstanceAs(future2);
        assertThat(record.getStatusCode()).isEqualTo(AppSearchResult.RESULT_OK);
        assertThat(record.getErrorMessage()).isNull();
        assertThat(record.isFailedAndProcessed()).isFalse();
        assertThat(record.getConsecutiveFailureCount()).isEqualTo(5);
    }

    @Test
    public void testResetFailureCount_resetsToZero() {
        CompletableFuture<AppSearchUserInstance> future = new CompletableFuture<>();
        AppSearchUserInstanceRecord record = new AppSearchUserInstanceRecord(future);
        for (int i = 0; i < 5; i++) {
            record.reportFailure(new Exception("error"));
            if (i < 4) {
                record.update(new CompletableFuture<>());
            }
        }

        assertThat(record.getConsecutiveFailureCount()).isEqualTo(5);

        record.resetFailureCount();

        assertThat(record.getConsecutiveFailureCount()).isEqualTo(0);
    }
}
