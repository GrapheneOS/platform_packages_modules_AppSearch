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
import android.app.appsearch.AppSearchEnvironmentFactory;
import android.app.appsearch.checker.initialization.qual.UnderInitialization;
import android.app.appsearch.checker.nullness.qual.RequiresNonNull;
import android.util.Log;

import com.android.internal.annotations.GuardedBy;
import com.android.internal.annotations.VisibleForTesting;
import com.android.server.appsearch.AppSearchMetricsProto.AppSearchInitializationLog;
import com.android.server.appsearch.AppSearchMetricsProto.AppSearchInitializationLog.Record;
import com.android.server.appsearch.external.localstorage.stats.InitializeStats;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Saves the history of AppSearch initializations read from file for a user.
 *
 * <p>Maintains a persistent log for each user of all initializations in the retention period.
 */
public final class InitializationLog {
    public static final String INITIALIZATION_LOG_FILE = "appsearch_init_log";
    private static final String TAG = "AppSearchInitLog";

    private final ReadWriteLock mReadWriteLock = new ReentrantReadWriteLock();
    private final ServiceAppSearchConfig mConfig;

    @GuardedBy("mReadWriteLock")
    private final File mFile;

    @GuardedBy("mReadWriteLock")
    private List<Record> mRecords;

    public InitializationLog(@NonNull File fileParentPath, @NonNull ServiceAppSearchConfig config) {
        Objects.requireNonNull(fileParentPath);
        mConfig = Objects.requireNonNull(config);
        mFile = AppSearchEnvironmentFactory.getEnvironmentInstance()
                        .getFile(fileParentPath, INITIALIZATION_LOG_FILE);
        readLogFromFile();
    }

    /**
     * Logs an initialization event, pruning any records older than the retention period and
     * persisting to disk.
     *
     * @param initStats The initialization statistics.
     * @param errorMessage Optional error message if an exception occurred during initialization.
     */
    public void logInitialization(
            @NonNull InitializeStats initStats, @Nullable String errorMessage) {
        Objects.requireNonNull(initStats);
        long currentTimeMillis = System.currentTimeMillis();
        Record.Builder recordBuilder =
                Record.newBuilder()
                        .setTimestampMillis(currentTimeMillis)
                        .setStatusCode(initStats.getStatusCode())
                        .setHasReset(initStats.hasReset())
                        .setDocumentStoreDataStatus(initStats.getNativeDocumentStoreDataStatus())
                        .setSchemaStoreRecoveryCause(initStats.getNativeSchemaStoreRecoveryCause())
                        .setDocumentStoreRecoveryCause(
                                initStats.getNativeDocumentStoreRecoveryCause())
                        .setIndexRestorationCause(initStats.getNativeIndexRestorationCause())
                        .setTotalDocumentCount(initStats.getNativeDocumentCount())
                        .setIntegerIndexRestorationCause(
                                initStats.getNativeIntegerIndexRestorationCause())
                        .setEmbeddingIndexRestorationCause(
                                initStats.getNativeEmbeddingIndexRestorationCause())
                        .setQualifiedIdJoinIndexRestorationCause(
                                initStats.getNativeQualifiedIdJoinIndexRestorationCause())
                        .setNativeFailureStage(initStats.getNativeFailureStageCode().getNumber());
        if (errorMessage != null) {
            recordBuilder.setErrorMessage(errorMessage);
        }
        Record record = recordBuilder.build();

        mReadWriteLock.writeLock().lock();
        try {
            long retentionPeriodMillis = mConfig.getInitializationLogRetentionPeriodMillis();
            long cutoffMillis = currentTimeMillis - retentionPeriodMillis;
            if (!mRecords.isEmpty() && mRecords.get(0).getTimestampMillis() < cutoffMillis) {
                int firstValidIndex = -1;
                for (int i = 0; i < mRecords.size(); i++) {
                    if (mRecords.get(i).getTimestampMillis() >= cutoffMillis) {
                        firstValidIndex = i;
                        break;
                    }
                }
                if (firstValidIndex == -1) {
                    mRecords = new ArrayList<>();
                } else {
	            mRecords.subList(0, firstValidIndex).clear();
                }
            } else if (!(mRecords instanceof ArrayList)) {
                mRecords = new ArrayList<>(mRecords);
            }
            mRecords.add(record);
            updateFileLocked();
        } finally {
            mReadWriteLock.writeLock().unlock();
        }
    }

    /**
     * Gets the list of initialization records stored for the user in the retention period.
     */
    @NonNull
    public List<Record> getRecords() {
        mReadWriteLock.readLock().lock();
        try {
            return new ArrayList<Record>(mRecords);
        } finally {
            mReadWriteLock.readLock().unlock();
        }
    }

    /** Clears the initialization log both in memory and on disk. */
    public void clear() {
        mReadWriteLock.writeLock().lock();
        try {
            mRecords = Collections.emptyList();
            if (mFile.exists()) {
                mFile.delete();
            }
        } finally {
            mReadWriteLock.writeLock().unlock();
        }
    }

    @RequiresNonNull("mFile")
    @VisibleForTesting
    void readLogFromFile(@UnderInitialization InitializationLog this) {
        mReadWriteLock.writeLock().lock();
        try (InputStream in = new FileInputStream(mFile)) {
            AppSearchInitializationLog logProto = AppSearchInitializationLog.parseFrom(in);
            mRecords = new ArrayList<>(logProto.getRecordsList());
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Failed to read initialization log from file", e);
            mRecords = Collections.emptyList();
        } finally {
            mReadWriteLock.writeLock().unlock();
        }
    }

    @GuardedBy("mReadWriteLock")
    private void updateFileLocked() {
        AppSearchInitializationLog logProto =
                AppSearchInitializationLog.newBuilder()
                        .addAllRecords(mRecords)
                        .build();
        try (FileOutputStream out = new FileOutputStream(mFile)) {
            logProto.writeTo(out);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Failed to dump initialization log into file", e);
        }
    }
}
