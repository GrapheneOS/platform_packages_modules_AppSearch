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

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.appsearch.AppSearchResult;
import android.app.appsearch.exceptions.AppSearchException;
import android.os.SystemClock;

import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

/**
 * Encapsulates the Future of an AppSearchUserInstance along with metadata tracking its creation
 * status to support exponential back-off on repeated failures.
 *
 * <p>This class is not thread safe.
 */
public final class AppSearchUserInstanceRecord {
    private static final String TAG = "AppSearchUserInstanceRe";

    @NonNull private Future<AppSearchUserInstance> mUserInstanceFuture;
    @AppSearchResult.ResultCode private int mStatusCode;
    @Nullable private String mErrorMessage;
    private int mConsecutiveFailureCount;
    private long mLastAttemptTimestampMillis;
    private boolean mIsFailedAndProcessed;

    /** Creates a new record for a user instance. */
    public AppSearchUserInstanceRecord(@NonNull Future<AppSearchUserInstance> userInstanceFuture) {
        mUserInstanceFuture = Objects.requireNonNull(userInstanceFuture);
        mStatusCode = AppSearchResult.RESULT_OK;
    }

    @NonNull
    public Future<AppSearchUserInstance> getFuture() {
        return mUserInstanceFuture;
    }

    @AppSearchResult.ResultCode
    public int getStatusCode() {
        return mStatusCode;
    }

    @Nullable
    public String getErrorMessage() {
        return mErrorMessage;
    }

    public int getConsecutiveFailureCount() {
        return mConsecutiveFailureCount;
    }

    public long getLastAttemptTimestampMillis() {
        return mLastAttemptTimestampMillis;
    }

    /**
     * Returns whether the instance future of the record has already failed.
     *
     * <p>If true, the future has completed unsuccessfully. If false, the future's state is
     * uncertain - it may have completed successfully, still be running or have completed
     * unsuccessfully.
     */
    public boolean isFailedAndProcessed() {
        return mIsFailedAndProcessed;
    }

    /** Updates the record with a new future for a retry attempt. */
    public void update(@NonNull Future<AppSearchUserInstance> instanceFuture) {
        mUserInstanceFuture = Objects.requireNonNull(instanceFuture);
        mStatusCode = AppSearchResult.RESULT_OK;
        mErrorMessage = null;
        mIsFailedAndProcessed = false;
    }

    /**
     * Reports a failure and updates the failure count and status.
     *
     * <p>This ensures that only the first failure for a given attempt increments the counter.
     * Failures are reported to the {@link AppSearchUserInstanceRecord} when the future is retrieved
     * rather than when the failure occurs. Consequently, the same failure will be reported multiple
     * times if there are multiple {@code get()} calls on the future.
     */
    public void reportFailure(Exception e) {
        if (mIsFailedAndProcessed) {
            return;
        }
        mStatusCode = AppSearchResult.RESULT_INTERNAL_ERROR;
        mErrorMessage = e.getMessage();
        if (e instanceof ExecutionException) {
            Throwable cause = e.getCause();
            if (cause instanceof AppSearchException) {
                AppSearchException ase = (AppSearchException) cause;
                mStatusCode = ase.getResultCode();
                mErrorMessage = ase.getMessage();
            }
        } else if (e instanceof CancellationException) {
            mStatusCode = AppSearchResult.RESULT_ABORTED;
        }
        mConsecutiveFailureCount++;
        mIsFailedAndProcessed = true;
        mLastAttemptTimestampMillis = SystemClock.elapsedRealtime();
    }

    /**
     * Resets the consecutive failure count to 0.
     *
     * <p>This should be called when the user instance is successfully created.
     */
    public void resetFailureCount() {
        mConsecutiveFailureCount = 0;
    }

    /**
     * Returns whether the exponential back-off period has expired, allowing a retry.
     *
     * <p>The rule is: currentTime > lastAttemptTimestamp + (2^failure_count - 1) ms. Cooldown
     * starts at 1ms for failure_count=1.
     */
    public boolean shouldRetry(long currentTimeMillis, @NonNull ServiceAppSearchConfig config) {
        if (!mIsFailedAndProcessed || mConsecutiveFailureCount == 0) {
            return true;
        }

        long maxBackoffMillis = config.getUserInstanceCreationMaxBackoffMillis();
        long backoffMillis =
                Math.min(
                        ((long)
                                        (Math.pow(
                                                        config.getUserInstanceCreationBackoffBase(),
                                                        mConsecutiveFailureCount)
                                                - 1))
                                * config.getUserInstanceCreationBackoffMultiplier(),
                        maxBackoffMillis);
        return currentTimeMillis > mLastAttemptTimestampMillis + backoffMillis;
    }
}
