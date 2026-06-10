/*
 * Copyright 2025 The Android Open Source Project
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

import static android.app.appsearch.AppSearchResult.RESULT_OK;

import android.annotation.Hide;
import android.annotation.IntDef;
import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.appsearch.AppSearchEnvironmentFactory;
import android.app.appsearch.AppSearchResult;
import android.app.appsearch.util.LogUtil;
import android.content.Context;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.os.UserHandle;
import android.util.ArraySet;
import android.util.Log;

import com.android.server.appsearch.external.localstorage.AppSearchImpl;
import com.android.server.appsearch.external.localstorage.AppSearchLogger;
import com.android.server.appsearch.external.localstorage.converter.ResultCodeToProtoConverter;
import com.android.server.appsearch.external.localstorage.stats.CallStats;
import com.android.server.appsearch.indexer.PersistableBundleSettingsStore;

import com.google.android.icing.IcingSearchEngineInterface;
import com.google.android.icing.proto.BatchPutResultProto;
import com.google.android.icing.proto.InitializeResultProto;
import com.google.android.icing.proto.PersistToDiskResultProto;
import com.google.android.icing.proto.PersistType;
import com.google.android.icing.proto.PutDocumentRequest;
import com.google.android.icing.proto.ResetResultProto;
import com.google.android.icing.proto.ResultSpecProto;
import com.google.android.icing.proto.SchemaProto;
import com.google.android.icing.proto.ScoringSpecProto;
import com.google.android.icing.proto.SearchResultProto;
import com.google.android.icing.proto.SearchSpecProto;
import com.google.android.icing.proto.SetSchemaResultProto;
import com.google.android.icing.proto.StatusProto;
import com.google.android.icing.proto.TermMatchType;

import java.io.File;
import java.io.IOException;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Utils to migrate data from AppSearch to IsolatedStorage.
 */
@Hide
public class DataMigrationUtil {
    private DataMigrationUtil() {}

    private static final String TAG = "IcingDataMigration";

    public static final String AEGIS_MIGRATION_FILE = "data_migration_status";
    public static final String AISEAL_MIGRATION_FILE = "aiseal_data_migration_status";

    // These directories will still be used no matter which backend we are connecting.
    // So we need to keep them during host icing storage wipe.
    private static final Set<String> EXCLUDED_ICING_DIRS =
            new HashSet<>(Arrays.asList("blob_dir", "account_dir"));

    // We try at max 3 times to do the migration if there is some failures for putDocument.
    // For other kinds of failures, we don't respect this limit and will retry until it succeeds.
    public static final int MAX_RETRY_TIMES_FOR_FAILED_PUTS = 3;

    // median doc size is 700b.
    // half of the maxBytesPerPage is 64_000b.
    // so 64_000 / 700 ~= 95 results per page.
    public static final int MAX_RESULTS_PER_PAGE = 95;

    /**
     * Enums representing current status of data migration between host and VMs.
     */
    @Hide
    @Retention(RetentionPolicy.SOURCE)
    @IntDef(
            value = {
                MIGRATION_COMPLETED,
                MIGRATE_HOST_TO_VM,
                MIGRATE_AEGIS_TO_AISEAL,
                MIGRATE_VM_TO_HOST,
                MIGRATE_AISEAL_TO_AEGIS,
            })
    public @interface DataMigrationStatus {}

    public static final int MIGRATION_COMPLETED = 0;
    public static final int MIGRATE_HOST_TO_VM = 1;
    public static final int MIGRATE_AEGIS_TO_AISEAL = 2;
    public static final int MIGRATE_VM_TO_HOST = 3;
    public static final int MIGRATE_AISEAL_TO_AEGIS = 4;
    public static final int MIGRATE_AISEAL_TO_HOST = 5;

    /** Converts a {@link DataMigrationStatus} int to a human-readable direction string. */
    @NonNull
    public static String getMigrationDirectionString(@DataMigrationStatus int status) {
        switch (status) {
            case MIGRATE_HOST_TO_VM:
                return "Host to VM";
            case MIGRATE_AEGIS_TO_AISEAL:
                return "Aegis to AISeal";
            case MIGRATE_VM_TO_HOST:
                return "VM (Aegis) to Host";
            case MIGRATE_AISEAL_TO_AEGIS:
                return "AISeal to Aegis";
            case MIGRATE_AISEAL_TO_HOST:
                return "AISeal to Host";
            case MIGRATION_COMPLETED:
                return "N/A";
            default:
                return "Unknown (" + status + ")";
        }
    }

    /** Checks if data migration is needed from AppSearch to Isolated Storage. */
    // TODO(b/407815165) Right now just check if the icing/version on host exists
    //  We can persist a file to save the migration status, so dir deletion could happen later.
    @DataMigrationStatus
    public static int needDataMigration(
            @NonNull Context userContext, @NonNull UserHandle userHandle, boolean isAiSealEnabled) {
        File appSearchDir =
                AppSearchEnvironmentFactory.getEnvironmentInstance()
                        .getAppSearchDir(userContext, userHandle);
        File icingVersion = new File(appSearchDir, "icing/version");

        // 1. Check if we have data on the host (icing/version exists)
        if (icingVersion.exists()) {
            Log.i(TAG, "Migration from host to VM is needed.");
            return MIGRATE_HOST_TO_VM;
        }

        // 2. If no host data, check if we need to migrate between Aegis and AISeal
        File aegisMigrationStatus = new File(appSearchDir, AEGIS_MIGRATION_FILE);
        File aiSealMigrationStatus = new File(appSearchDir, AISEAL_MIGRATION_FILE);

        if (isAiSealEnabled) {
            // If Aegis was populated but AISeal hasn't been migrated to yet
            if (aegisMigrationStatus.exists()) {
                Log.i(TAG, "Migration from Aegis to AISeal is needed.");
                return MIGRATE_AEGIS_TO_AISEAL;
            }
        } else {
            // If AISeal was populated but we want to go back to Aegis or Host
            if (aiSealMigrationStatus.exists()) {
                Log.i(TAG, "Migration out of AISeal is needed.");
                return MIGRATE_AISEAL_TO_AEGIS;
            }
        }

        Log.i(TAG, "Migration has already been performed.");
        return MIGRATION_COMPLETED;
    }

    /** Checks if a specific migration status file exists. */
    public static boolean migrationStatusFileExists(
            @NonNull UserHandle userHandle,
            @NonNull File appSearchDir,
            @NonNull String statusFileName) {
        try {
            File statusFile = new File(appSearchDir, statusFileName);
            return statusFile.exists();
        } catch (Exception e) {
            Log.e(
                    TAG,
                    "Exception thrown while checking migration status file for " + userHandle,
                    e);
        }
        return false;
    }

    /** deletes the migration status file if it exists. */
    public static void deleteMigrationStatus(
            @NonNull UserHandle userHandle,
            @NonNull File appSearchDir,
            @NonNull String statusFileName) {
        try {
            File icingMigrationStatus = new File(appSearchDir, statusFileName);
            if (icingMigrationStatus.exists())  {
                String migrationType =
                        statusFileName.equals(AEGIS_MIGRATION_FILE) ? "Aegis" : "AISeal";
                Log.i(TAG, migrationType + " data migration was run before for " + userHandle);
                icingMigrationStatus.delete();
            }
        } catch (Exception e) {
            Log.e(TAG,
                    "Exception thrown while checking migration status "
                            + "file for " + userHandle,
                    e);
        }
    }

    /**
     * Writes the migration status file.
     *
     * <p>The status file will be created if it doesn't exist.
     *
     * @param appSearchDir The directory where the migration status file should be created.
     * @param migrationStats The migration stats to be written to the file. If null, the write will
     *     be skipped.
     */
    public static void writeMigrationStatus(
            @NonNull File appSearchDir,
            @NonNull String statusFileName,
            @Nullable DataMigrationStats migrationStats) {
        try {
            // TODO(b/407815165) right now we just create this file
            //  to mark migration done successfully.
            //  In the future we might want to create the file
            //  earlier and put different statuses for
            //  different stages during migration.
            File icingMigrationStatus = new File(appSearchDir, statusFileName);
            icingMigrationStatus.createNewFile();

            // Also dump the migration stats
            if (migrationStats != null) {
                PersistableBundleSettingsStore.writeBundle(
                        icingMigrationStatus, migrationStats.getBundle());
            }
        } catch (IOException e) {
            Log.e(TAG, "Failed to write migration status file", e);
        }
    }

    /**
     * Wipes source Icing directory after a successful migration.
     *
     * <p>Currently everything will be wiped except for blob_dir.
     *
     * @param icingDir
     */
    public static void wipeHostIcingStorage(@NonNull File icingDir) {
        if (icingDir.exists() && icingDir.isDirectory()) {
            File[] files = icingDir.listFiles();
            boolean all_deleted = true;
            if (files != null) {
                for (int i = 0; i < files.length; ++i) {
                    File file = files[i];
                    if (EXCLUDED_ICING_DIRS.contains(file.getName())) {
                        all_deleted = false;
                    } else {
                        if (!deleteDirectoryRecursively(file)) {
                            Log.e(TAG, "Data migration: failed to delete " + file.getName());
                            all_deleted = false;
                        }
                    }
                }
            }

            // icingDir is now empty. We can just delete it.
            if (all_deleted) {
                icingDir.delete();
            }
        }
    }

    // Returns true if file/directory gets deleted. false otherwise.
    private static boolean deleteDirectoryRecursively(@NonNull File dir) {
        if (!dir.exists()) {
            return true;
        }
        if (dir.isDirectory()) {
            File[] files = dir.listFiles();
            if (files != null) {
                for (int i = 0; i < files.length; ++i) {
                    deleteDirectoryRecursively(files[i]);
                }
            }
        }
        return dir.delete();
    }

    /**
     * Copies all the data from the source to the destination.
     *
     * <p>{@code source} won't be modified by this method.
     *
     * <p>This method calls AppSearchImpl's thread-safe APIs for source.
     */
    private static StatusProto copyData(
            @NonNull AppSearchImpl source,
            @NonNull IcingSearchEngineInterface destination,
            boolean resetDestination,
            boolean forceOverride,
            @NonNull DataMigrationStats migrationStats) {
        // TODO(b/407815165): Either remove this limit or make it configurable in future.
        int maxBytesPerPage =
                IsolatedStorageServiceManager.DEFAULT_MAX_PAGE_BYTES_LIMIT_FOR_ISOLATED_STORAGE;

        if (resetDestination) {
            // Clear all current data from icing instance and reinitialize it.
            ResetResultProto resetResult = destination.reset();
            migrationStats.setResetStatus(resetResult.getStatus().getCode().getNumber());
            if (resetResult.getStatus().getCode() != StatusProto.Code.OK) {
                return resetResult.getStatus();
            }

            Log.i(TAG, "Destination reset during data migration successful");
        }

        // Step-1 Set schema in destination by getting schema from source.
        SchemaProto rawSchema = source.rawGetSchema();
        SetSchemaResultProto setSchemaResult = destination.setSchema(rawSchema, forceOverride);
        migrationStats.setSetSchemaStatus(setSchemaResult.getStatus().getCode().getNumber());
        if (setSchemaResult.getStatus().getCode() != StatusProto.Code.OK) {
            return setSchemaResult.getStatus();
        }

        Log.i(TAG, "Set Schema during data migration successful");

        // Step-2 Query all documents from source using an empty query.
        //
        // TODO(b/407815165) Add exception handling for any exceptions while querying.
        //
        // TODO(b/407815165) Add logic to queue any incoming changes during copy.
        SearchSpecProto searchSpec =
                SearchSpecProto.newBuilder()
                        .setQuery("") // an empty query will return all docs.
                        .setTermMatchType(TermMatchType.Code.PREFIX)
                        .build();
        SearchResultProto searchResult =
                source.rawSearch(
                        searchSpec,
                        ScoringSpecProto.newBuilder().build(),
                        ResultSpecProto.newBuilder()
                                .setNumTotalBytesPerPageThreshold(maxBytesPerPage)
                                .setNumPerPage(MAX_RESULTS_PER_PAGE)
                                .setNumToScore(Integer.MAX_VALUE)
                                .build());
        migrationStats.setQueryStatus(searchResult.getStatus().getCode().getNumber());
        if (searchResult.getStatus().getCode() != StatusProto.Code.OK) {
            return searchResult.getStatus();
        }

        Log.i(TAG, "Querying documents from source for data migration successful");

        // Step-3 Put all documents in searchResult in destination using a batchPut call.
        long nextPageToken = searchResult.getNextPageToken();
        ArraySet<Integer> putStatusCodes = new ArraySet<>();
        long totalDocsSucceeded = 0L;
        long totalDocsFailed = 0L;
        StatusProto.Code lastFailedPutCode = StatusProto.Code.OK;
        // Migrate docs
        while (searchResult != null && searchResult.getResultsCount() > 0) {
            PutDocumentRequest.Builder requestBuilder = PutDocumentRequest.newBuilder();
            for (int i = 0; i < searchResult.getResultsCount(); ++i) {
                requestBuilder.addDocuments(searchResult.getResults(i).getDocument());
            }
            BatchPutResultProto batchPutResult = destination.batchPut(requestBuilder.build());
            // TODO(b/407815165) Either return error if some put fails (if we cannot tolerate data
            //  loss) or save IDs for documents that failed to index in order to retry / log.
            if (batchPutResult.getStatus().getCode() != StatusProto.Code.OK) {
                lastFailedPutCode = batchPutResult.getStatus().getCode();
                putStatusCodes.add(lastFailedPutCode.getNumber());
                Log.w(
                        TAG,
                        "Error calling batchPut during data migration "
                                + batchPutResult.getStatus().getMessage());
            }
            int count = batchPutResult.getPutResultProtosCount();
            for (int i = 0; i < count; ++i) {
                StatusProto putResult = batchPutResult.getPutResultProtos(i).getStatus();
                putStatusCodes.add(putResult.getCode().getNumber());
                if (putResult.getCode() != StatusProto.Code.OK) {
                    lastFailedPutCode = putResult.getCode();
                    ++totalDocsFailed;
                } else {
                    ++totalDocsSucceeded;
                }
            }
            searchResult = source.rawGetNextPage(nextPageToken);
        }
        Log.i(TAG, "Successfully migrated " + totalDocsSucceeded + " documents");
        Log.i(TAG, "Failed to migrate " + totalDocsFailed + " documents");
        if (!putStatusCodes.isEmpty()) {
            int[] statusCodes = new int[putStatusCodes.size()];
            int i = 0;
            for (Integer code : putStatusCodes) {
                statusCodes[i++] = code;
            }
            migrationStats.setPutStatus(statusCodes);
        }
        migrationStats.setNumberOfDocsSucceeded(totalDocsSucceeded);
        migrationStats.setNumberOfDocsFailed(totalDocsFailed);

        // Migrate blobs
        // As blob API is introduced in B, we don't anticipate it is being widely used, so we
        // will go ahead switch to the VM even if blob migration fails.
        destination.putBlobInfos(source.rawGetAllBlobInfos());

        // Check if we want to retry for failed puts
        int totalTriedTimes = migrationStats.getDataMigrationRunCounter();
        if (lastFailedPutCode != StatusProto.Code.OK
                && totalTriedTimes < MAX_RETRY_TIMES_FOR_FAILED_PUTS) {
            return StatusProto.newBuilder().setCode(lastFailedPutCode).build();
        }

        // Step-4 Persist the change to disk.
        PersistToDiskResultProto persistResultProto = destination.persistToDisk(
                PersistType.Code.FULL);
        migrationStats.setFlushStatus(persistResultProto.getStatus().getCode().getNumber());
        if (persistResultProto.getStatus().getCode() != StatusProto.Code.OK) {
            Log.w(TAG, "PersistToDisk Full failed");
            return persistResultProto.getStatus();
        }

        migrationStats.setDataMigrationStatus(StatusProto.Code.OK.getNumber());
        return StatusProto.newBuilder().setCode(StatusProto.Code.OK).build();
    }

    /**
     * Runs data migration for the specified user to move data from {@code source} to {@code dest}.
     *
     * <p>{@code dest} must be instantiated with all VM options enabled.
     *
     * @param userContext User Context
     * @param userHandle User to run migration for
     * @param source {@link AppSearchImpl} instance for the source.
     * @param dest {@link IcingSearchEngineInterface} instance for the destination.
     * @param enableVm Whether to enable VM after migration for the destination.
     * @param logger {@link AppSearchLogger} to log the migration stats if available.
     * @param statusFileName Name of the marker file to persist migration status.
     * @param dataMigrationStatus The migration direction or type enum.
     */
    @NonNull
    public static DataMigrationStats runDataMigrationForUser(
            @NonNull Context userContext,
            @NonNull UserHandle userHandle,
            @NonNull AppSearchImpl source,
            @NonNull IcingSearchEngineInterface dest,
            boolean enableVm,
            @Nullable AppSearchLogger logger,
            @NonNull String statusFileName,
            @DataMigrationStatus int dataMigrationStatus) {
        long totalLatencyStartTimeMillis =
                SystemClock.elapsedRealtime();
        @AppSearchResult.ResultCode int statusCode =
                RESULT_OK;
        File appSearchDir =
                AppSearchEnvironmentFactory.getEnvironmentInstance()
                        .getAppSearchDir(userContext, userHandle);
        DataMigrationStats migrationStats =
                new DataMigrationStats();

        int prevNumberOfMigrationRun = 0;
        try {
            // Check data migration file status.
            File dataMigrationStatusFile = new File(appSearchDir, statusFileName);
            DataMigrationStats prevDataMigrationStats = new DataMigrationStats();
            prevDataMigrationStats.setDataMigrationRunCounter(0);

            if (dataMigrationStatusFile.exists()) {
                try {
                    PersistableBundle bundle =
                            PersistableBundleSettingsStore.readBundle(dataMigrationStatusFile);
                    if (!bundle.isEmpty()) {
                        prevDataMigrationStats.setBundle(bundle);
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Fail to read previous data migration stats.", e);
                }
            }
            prevNumberOfMigrationRun = prevDataMigrationStats.getDataMigrationRunCounter();
            migrationStats.setDataMigrationRunCounter(
                    prevNumberOfMigrationRun + 1);
            migrationStats.setDataMigrationDirection(
                    getMigrationDirectionString(dataMigrationStatus));
            migrationStats.setDataMigrationTimestampMillis(System.currentTimeMillis());

            DataMigrationUtil.runDataMigrationForUserImpl(
                    userContext, userHandle, source, dest, enableVm, migrationStats);
            statusCode =
                    ResultCodeToProtoConverter.toResultCode(
                            StatusProto.Code.forNumber(
                                    migrationStats.getDataMigrationStatus()));
        } catch (Exception e) {
            Log.e(TAG, "Fail to migrate the data.", e);
            statusCode = AppSearchResult
                    .throwableToFailedResult(e)
                    .getResultCode();
        } finally {
            // Always dump the migration stats if method gets called.
            int totalLatencyMillis =
                    (int) (SystemClock.elapsedRealtime() - totalLatencyStartTimeMillis);
            migrationStats.setDataMigrationDurationMillis(totalLatencyMillis);
            DataMigrationUtil.writeMigrationStatus(appSearchDir, statusFileName, migrationStats);

            if (logger != null) {
                CallStats.Builder callStatsBuilder =
                        new CallStats.Builder()
                                .setStatusCode(statusCode)
                                .setCallReceivedTimestampMillis(totalLatencyStartTimeMillis)
                                .setTotalLatencyMillis(totalLatencyMillis)
                                // We re-purpose this to be the counter for previous runs.
                                .setEstimatedBinderLatencyMillis(prevNumberOfMigrationRun)
                                .setCallType(
                                        CallStats
                                                .INTERNAL_CALL_TYPE_ISOLATED_STORAGE_DATA_MIGRATION)
                                .setLaunchVmEnabled(source.isVmEnabled());
                if (migrationStats != null) {
                    callStatsBuilder.setNumOperationsSucceeded(
                            (int) migrationStats.getNumberOfDocsSucceeded());
                    callStatsBuilder.setNumOperationsFailed(
                            (int) migrationStats.getNumberOfDocsFailed());
                }
                logger.logStats(
                        callStatsBuilder.build());
            }
        }

        return migrationStats;
    }

    /**
     * Runs data migration for the specified user to move data from {@code source} to {@code dest}.
     *
     * <p>{@code dest} must be instantiated with all VM options enabled.
     *
     * @param context User Context
     * @param userHandle User to run migration for
     * @param source {@link AppSearchImpl} instance for the source.
     * @param dest {@link IcingSearchEngineInterface} instance for the destination.
     * @param enableVm Whether to enable VM after migration for the destination.
     * @param migrationStats out object to hold migration stats.
     */
    @NonNull
    private static void runDataMigrationForUserImpl(
            @NonNull Context context,
            @NonNull UserHandle userHandle,
            @NonNull AppSearchImpl source,
            @NonNull IcingSearchEngineInterface dest,
            boolean enableVm,
            @NonNull DataMigrationStats migrationStats) {
        InitializeResultProto initResult = dest.initialize();
        migrationStats.setVMInitStatus(initResult.getStatus().getCode().getNumber());
        if (initResult.getStatus().getCode() != StatusProto.Code.OK) {
            // TODO(b/430610163) we can dump the migration stats for failure cases.
            Log.e(TAG,
                    "Failed to initialize Isolated Storage Icing!"
                            + " Status code: "
                            + initResult.getStatus().getCode().getNumber());
            migrationStats.setDataMigrationStatus(StatusProto.Code.INTERNAL.getNumber());
            return;
        }

        // TODO(b/407815165) probably this should be moved to AppSearchImpl so lock can be
        //  grabbed there.
        StatusProto status =
                DataMigrationUtil.copyData(source, dest,
                        /* resetDestination= */ true,
                        /* forceOverride= */ true,
                        migrationStats);
        migrationStats.setDataMigrationStatus(status.getCode().getNumber());

        // TODO(b/407815165) Rework those logging and put useful information in the marker file, so
        //  dumpsys can read and print those information.
        Log.i(TAG, "Data migration status: " + status);
        if (status.getCode() != StatusProto.Code.OK) {
            Log.e(TAG,
                    "Data migration: failed with status code: "
                            + status.getCode().getNumber()
                            + ", status message: "
                            + status.getMessage());
            return;
        }

        // Migration succeeded. Switch to the isolated instance.
        boolean wasVmEnabled = source.isVmEnabled();
        IcingSearchEngineInterface priorIcingSearchEngine =
                source.swapIcingSearchEngineLocked(dest, enableVm);
        if (wasVmEnabled) {
            wipeVmStorage(priorIcingSearchEngine);
        }
        // Destroy the current instance.
        priorIcingSearchEngine.close();
        if (LogUtil.INFO) {
            Log.i(TAG, "Data migration: wiping source directory.");
        }

        if (enableVm) {
            File appSearchDir =
                    AppSearchEnvironmentFactory.getEnvironmentInstance()
                            .getAppSearchDir(context, userHandle);
            File icingDir = new File(appSearchDir, "icing");
            wipeHostIcingStorage(icingDir);
        }
    }

    private static void wipeVmStorage(@NonNull IcingSearchEngineInterface priorEngine) {
        // Wipe data inside the source IcingSearchEngine before closing it.
        // This is especially important for VM backends like AISeal where we
        // don't have a direct deleteVm() API yet.
        try {
            priorEngine.reset();
            Log.i(TAG, "Successfully reset source IcingSearchEngine");
        } catch (Exception e) {
            Log.e(TAG, "Failed to reset source IcingSearchEngine", e);
        }
    }

    /** Orchestrates cleanup after a successful reverse migration. */
    public static void executePostReverseMigrationCleanup(
            @NonNull Context context,
            @NonNull UserHandle userHandle,
            @NonNull File appSearchDir,
            boolean fromAiSeal,
            @Nullable IsolatedStorageServiceManager manager) {
        if (fromAiSeal) {
            deleteMigrationStatus(userHandle, appSearchDir, AISEAL_MIGRATION_FILE);
            if (manager != null) {
                manager.deleteActiveVm();
            }
        } else {
            if (manager != null) {
                manager.deleteActiveVm();
            } else {
                IsolatedStorageServiceManager.cleanUp(context, unused -> {});
            }
            deleteMigrationStatus(userHandle, appSearchDir, AEGIS_MIGRATION_FILE);
        }
    }
}
