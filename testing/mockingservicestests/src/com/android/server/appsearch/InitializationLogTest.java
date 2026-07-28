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

import static com.android.server.appsearch.InitializationLog.INITIALIZATION_LOG_FILE;

import static com.google.common.truth.Truth.assertThat;

import static org.mockito.Mockito.when;

import android.app.appsearch.AppSearchResult;

import com.android.server.appsearch.AppSearchMetricsProto.AppSearchInitializationLog;
import com.android.server.appsearch.AppSearchMetricsProto.AppSearchInitializationLog.Record;
import com.android.server.appsearch.external.localstorage.stats.InitializeStats;

import com.android.server.appsearch.icing.proto.InitializeStatsProto;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.Mockito;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

public class InitializationLogTest {
    @Rule public TemporaryFolder mTemporaryFolder = new TemporaryFolder();
    private File mFileParentPath;
    private ServiceAppSearchConfig mConfig;
    private InitializationLog mInitializationLog;

    @Before
    public void setUp() throws Exception {
        mFileParentPath = mTemporaryFolder.newFolder();
        mConfig = Mockito.mock(ServiceAppSearchConfig.class);
        when(mConfig.getInitializationLogRetentionPeriodMillis())
                .thenReturn(TimeUnit.DAYS.toMillis(30));
        mInitializationLog = new InitializationLog(mFileParentPath, mConfig);
    }

    @Test
    public void testLogInitialization_persistsAndLoadsFromFile() throws IOException {
        InitializeStats initStats =
                new InitializeStats.Builder()
                        .setStatusCode(AppSearchResult.RESULT_OK)
                        .setHasReset(true)
                        .setNativeDocumentStoreDataStatus(
                                InitializeStats.DOCUMENT_STORE_DATA_STATUS_NO_DATA_LOSS)
                        .setNativeSchemaStoreRecoveryCause(InitializeStats.RECOVERY_CAUSE_NONE)
                        .setNativeDocumentStoreRecoveryCause(InitializeStats.RECOVERY_CAUSE_NONE)
                        .setNativeIndexRestorationCause(InitializeStats.RECOVERY_CAUSE_NONE)
                        .setNativeDocumentCount(42)
                        .setNativeIntegerIndexRestorationCause(
                                InitializeStats.RECOVERY_CAUSE_IO_ERROR)
                        .setNativeEmbeddingIndexRestorationCause(
                                InitializeStats.RECOVERY_CAUSE_NONE)
                        .setNativeQualifiedIdJoinIndexRestorationCause(
                                InitializeStats.RECOVERY_CAUSE_DATA_LOSS)
                        .setNativeFailureStageCode(
                                InitializeStatsProto.FailureStage.Code.BASE_DIRECTORY_CREATION)
                        .build();


        long beforeMillis = System.currentTimeMillis();
        mInitializationLog.logInitialization(initStats, "test error message");
        long afterMillis = System.currentTimeMillis();

        List<Record> records = mInitializationLog.getRecords();
        assertThat(records).hasSize(1);
        Record record = records.get(0);
        assertThat(record.getTimestampMillis()).isAtLeast(beforeMillis);
        assertThat(record.getTimestampMillis()).isAtMost(afterMillis);
        assertThat(record.getStatusCode()).isEqualTo(AppSearchResult.RESULT_OK);
        assertThat(record.getHasReset()).isTrue();
        assertThat(record.getDocumentStoreDataStatus())
                .isEqualTo(InitializeStats.DOCUMENT_STORE_DATA_STATUS_NO_DATA_LOSS);
        assertThat(record.getSchemaStoreRecoveryCause())
                .isEqualTo(InitializeStats.RECOVERY_CAUSE_NONE);
        assertThat(record.getDocumentStoreRecoveryCause())
                .isEqualTo(InitializeStats.RECOVERY_CAUSE_NONE);
        assertThat(record.getIndexRestorationCause())
                .isEqualTo(InitializeStats.RECOVERY_CAUSE_NONE);
        assertThat(record.getTotalDocumentCount()).isEqualTo(42);
        assertThat(record.getErrorMessage()).isEqualTo("test error message");
        assertThat(record.getIntegerIndexRestorationCause())
                .isEqualTo(InitializeStats.RECOVERY_CAUSE_IO_ERROR);
        assertThat(record.getEmbeddingIndexRestorationCause())
                .isEqualTo(InitializeStats.RECOVERY_CAUSE_NONE);
        assertThat(record.getQualifiedIdJoinIndexRestorationCause())
                .isEqualTo(InitializeStats.RECOVERY_CAUSE_DATA_LOSS);
        assertThat(record.getNativeFailureStage())
                .isEqualTo(
                        InitializeStatsProto.FailureStage.Code.BASE_DIRECTORY_CREATION
                                .getNumber());

        // Verify that a new instance pointing to the same folder loads the persisted log from file.
        InitializationLog newLogInstance = new InitializationLog(mFileParentPath, mConfig);
        List<Record> loadedRecords = newLogInstance.getRecords();
        assertThat(loadedRecords).hasSize(1);
        Record loadedRecord = loadedRecords.get(0);
        assertThat(loadedRecord).isEqualTo(record);
    }

    @Test
    public void testLogInitialization_prunesOldRecordsOnWrite() throws IOException {
        long now = System.currentTimeMillis();
        long oldTimestamp = now - TimeUnit.DAYS.toMillis(31);
        long validTimestamp = now - TimeUnit.DAYS.toMillis(10);

        Record oldRecord =
                Record.newBuilder()
                        .setTimestampMillis(oldTimestamp)
                        .setStatusCode(AppSearchResult.RESULT_OK)
                        .setHasReset(false)
                        .setDocumentStoreDataStatus(
                                InitializeStats.DOCUMENT_STORE_DATA_STATUS_NO_DATA_LOSS)
                        .setSchemaStoreRecoveryCause(InitializeStats.RECOVERY_CAUSE_NONE)
                        .setDocumentStoreRecoveryCause(InitializeStats.RECOVERY_CAUSE_NONE)
                        .setIndexRestorationCause(InitializeStats.RECOVERY_CAUSE_NONE)
                        .setTotalDocumentCount(10)
                        .build();
        Record validRecord =
                Record.newBuilder()
                        .setTimestampMillis(validTimestamp)
                        .setStatusCode(AppSearchResult.RESULT_OK)
                        .setHasReset(false)
                        .setDocumentStoreDataStatus(
                                InitializeStats.DOCUMENT_STORE_DATA_STATUS_NO_DATA_LOSS)
                        .setSchemaStoreRecoveryCause(InitializeStats.RECOVERY_CAUSE_NONE)
                        .setDocumentStoreRecoveryCause(InitializeStats.RECOVERY_CAUSE_NONE)
                        .setIndexRestorationCause(InitializeStats.RECOVERY_CAUSE_NONE)
                        .setTotalDocumentCount(20)
                        .build();

        // Write existing records directly to file.
        AppSearchInitializationLog proto =
                AppSearchInitializationLog.newBuilder()
                        .addRecords(oldRecord)
                        .addRecords(validRecord)
                        .build();
        File logFile = new File(mFileParentPath, INITIALIZATION_LOG_FILE);
        try (FileOutputStream out = new FileOutputStream(logFile)) {
            proto.writeTo(out);
        }

        // Reading from file does not prune old records on read.
        InitializationLog logInstance = new InitializationLog(mFileParentPath, mConfig);
        List<Record> recordsOnRead = logInstance.getRecords();
        assertThat(recordsOnRead).hasSize(2);

        // Logging a new initialization prunes the old record at write time.
        InitializeStats newStats =
                new InitializeStats.Builder()
                        .setStatusCode(AppSearchResult.RESULT_OK)
                        .setHasReset(false)
                        .setNativeDocumentStoreDataStatus(
                                InitializeStats.DOCUMENT_STORE_DATA_STATUS_NO_DATA_LOSS)
                        .setNativeSchemaStoreRecoveryCause(InitializeStats.RECOVERY_CAUSE_NONE)
                        .setNativeDocumentStoreRecoveryCause(InitializeStats.RECOVERY_CAUSE_NONE)
                        .setNativeIndexRestorationCause(InitializeStats.RECOVERY_CAUSE_NONE)
                        .setNativeDocumentCount(30)
                        .build();
        logInstance.logInitialization(newStats, /* errorMessage= */ null);

        List<Record> updatedRecords = logInstance.getRecords();
        assertThat(updatedRecords).hasSize(2);
        assertThat(updatedRecords.get(0).getTimestampMillis()).isEqualTo(validTimestamp);
        assertThat(updatedRecords.get(1).getTotalDocumentCount()).isEqualTo(30);
    }

    @Test
    public void testClear() throws IOException {
        InitializeStats initStats =
                new InitializeStats.Builder()
                        .setStatusCode(AppSearchResult.RESULT_OK)
                        .setHasReset(false)
                        .setNativeDocumentStoreDataStatus(
                                InitializeStats.DOCUMENT_STORE_DATA_STATUS_NO_DATA_LOSS)
                        .setNativeSchemaStoreRecoveryCause(InitializeStats.RECOVERY_CAUSE_NONE)
                        .setNativeDocumentStoreRecoveryCause(InitializeStats.RECOVERY_CAUSE_NONE)
                        .setNativeIndexRestorationCause(InitializeStats.RECOVERY_CAUSE_NONE)
                        .setNativeDocumentCount(5)
                        .build();
        mInitializationLog.logInitialization(initStats, /* errorMessage= */ null);
        assertThat(mInitializationLog.getRecords()).hasSize(1);

        File logFile = new File(mFileParentPath, INITIALIZATION_LOG_FILE);
        assertThat(logFile.exists()).isTrue();

        mInitializationLog.clear();
        assertThat(mInitializationLog.getRecords()).isEmpty();
        assertThat(logFile.exists()).isFalse();
    }
}
