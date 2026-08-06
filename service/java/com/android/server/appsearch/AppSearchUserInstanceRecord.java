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

import com.android.internal.annotations.VisibleForTesting;

import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/**
 * Encapsulates the Future of an AppSearchUserInstance along with metadata tracking its creation
 * status to support exponential back-off on repeated failures.
 *
 * <p>This class is thread-safe.
 */
public final class AppSearchUserInstanceRecord {
    private static final String TAG = "AppSearchUserInstanceRe";

    public enum InstanceState {
        CREATING,
        CREATED,
        FAILED,
        CLOSED
    }

    @NonNull private CompletableFuture<AppSearchUserInstance> mOriginalFuture;
    @NonNull private CompletableFuture<AppSearchUserInstance> mChainedFuture;
    private InstanceState mState;
    @AppSearchResult.ResultCode private int mStatusCode;
    @Nullable private String mErrorMessage;
    private int mConsecutiveFailureCount;
    private long mLastAttemptTimestampMillis;
    private boolean mIsFailedAndProcessed;

    /** Creates a new record for a user instance. */
    public AppSearchUserInstanceRecord(
            @NonNull CompletableFuture<AppSearchUserInstance> originalFuture) {
        mOriginalFuture = Objects.requireNonNull(originalFuture);
        mStatusCode = AppSearchResult.RESULT_OK;
        mState = InstanceState.CREATING;
        setupCallbackLocked();
    }

    @NonNull
    public synchronized CompletableFuture<AppSearchUserInstance> getFuture() {
        return mChainedFuture;
    }

    @VisibleForTesting
    @NonNull
    public synchronized CompletableFuture<AppSearchUserInstance> getOriginalFuture() {
        return mOriginalFuture;
    }

    @NonNull
    public InstanceState getState() {
        return mState;
    }

    private void setCreated() {
        mState = InstanceState.CREATED;
    }

    void close() {
        mState = InstanceState.CLOSED;
    }

    @AppSearchResult.ResultCode
    public synchronized int getStatusCode() {
        return mStatusCode;
    }

    @Nullable
    public synchronized String getErrorMessage() {
        return mErrorMessage;
    }

    public synchronized int getConsecutiveFailureCount() {
        return mConsecutiveFailureCount;
    }

    public synchronized long getLastAttemptTimestampMillis() {
        return mLastAttemptTimestampMillis;
    }

    /**
     * Returns whether the instance future of the record has already failed.
     *
     * <p>If true, the future has completed unsuccessfully. If false, the future's state is
     * uncertain - it may have completed successfully, still be running or have completed
     * unsuccessfully.
     */
    public synchronized boolean isFailedAndProcessed() {
        return mIsFailedAndProcessed;
    }

    /** Updates the record with a new future for a retry attempt. */
    public synchronized void update(
            @NonNull CompletableFuture<AppSearchUserInstance> originalFuture) {
        mOriginalFuture = Objects.requireNonNull(originalFuture);
        mStatusCode = AppSearchResult.RESULT_OK;
        mErrorMessage = null;
        mIsFailedAndProcessed = false;
        mState = InstanceState.CREATING;
        setupCallbackLocked();
    }

    /** Cancels the original creation future. */
    public synchronized boolean cancel(boolean mayInterruptIfRunning) {
        return mOriginalFuture.cancel(mayInterruptIfRunning);
    }

    private void setupCallbackLocked() {
        final CompletableFuture<AppSearchUserInstance> finalFuture = mOriginalFuture;
        mChainedFuture =
                mOriginalFuture.whenComplete(
                        (instance, throwable) -> {
                            synchronized (this) {
                                if (mOriginalFuture != finalFuture) {
                                    return; // Ignore obsolete callback
                                }
                                if (throwable != null) {
                                    reportFailure(throwable);
                                } else {
                                    setCreated();
                                    resetFailureCount();
                                }
                            }
                        });
    }

    /**
     * Reports a failure and updates the failure count and status.
     *
     * <p>This ensures that only the first failure for a given attempt increments the counter.
     * Failures are reported automatically via the internal callback when the background creation
     * future completes.
     */
    private synchronized void reportFailure(@NonNull Throwable t) {
        if (mIsFailedAndProcessed) {
            return;
        }
        mStatusCode = AppSearchResult.RESULT_INTERNAL_ERROR;
        mErrorMessage = t.getMessage();
        Throwable cause = t;
        if (t instanceof ExecutionException || t instanceof CompletionException) {
            cause = t.getCause();
        }
        if (cause instanceof AppSearchException) {
            AppSearchException ase = (AppSearchException) cause;
            mStatusCode = ase.getResultCode();
            mErrorMessage = ase.getMessage();
        } else if (cause instanceof CancellationException) {
            mStatusCode = AppSearchResult.RESULT_ABORTED;
        }
        mConsecutiveFailureCount++;
        mIsFailedAndProcessed = true;
        mLastAttemptTimestampMillis = SystemClock.elapsedRealtime();
        mState = InstanceState.FAILED;
    }

    /**
     * Resets the consecutive failure count to 0.
     *
     * <p>This should be called when the user instance is successfully created.
     */
    private synchronized void resetFailureCount() {
        mConsecutiveFailureCount = 0;
    }

    /**
     * Returns whether the exponential back-off period has expired, allowing a retry.
     *
     * <p>The rule is: currentTime > lastAttemptTimestamp + (2^failure_count - 1) ms. Cooldown
     * starts at 1ms for failure_count=1.
     */
    public synchronized boolean shouldRetry(
            long currentTimeMillis, @NonNull ServiceAppSearchConfig config) {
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
