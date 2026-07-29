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

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.appsearch.util.LogUtil;
import android.os.DeadObjectException;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.UserHandle;
import android.util.Log;

import com.android.isolated_storage_service.IIcingSearchEngine;
import com.android.server.appsearch.ServiceAppSearchConfig;
import com.android.server.appsearch.util.MemInfoReader;

import com.google.android.icing.IcingSearchEngineInterface;
import com.google.android.icing.proto.BatchGetResultProto;
import com.google.android.icing.proto.BatchPutResultProto;
import com.google.android.icing.proto.BlobInfoProto;
import com.google.android.icing.proto.BlobProto;
import com.google.android.icing.proto.DebugInfoResultProto;
import com.google.android.icing.proto.DebugInfoVerbosity;
import com.google.android.icing.proto.DeleteByNamespaceResultProto;
import com.google.android.icing.proto.DeleteByQueryResultProto;
import com.google.android.icing.proto.DeleteBySchemaTypeResultProto;
import com.google.android.icing.proto.DeleteResultProto;
import com.google.android.icing.proto.DocumentProto;
import com.google.android.icing.proto.GetAllNamespacesResultProto;
import com.google.android.icing.proto.GetNextPageRequestProto;
import com.google.android.icing.proto.GetOptimizeInfoResultProto;
import com.google.android.icing.proto.GetResultProto;
import com.google.android.icing.proto.GetResultSpecProto;
import com.google.android.icing.proto.GetSchemaResultProto;
import com.google.android.icing.proto.GetSchemaTypeResultProto;
import com.google.android.icing.proto.HandleExpiredDocumentsResultProto;
import com.google.android.icing.proto.IcingSearchEngineOptions;
import com.google.android.icing.proto.InitializeResultProto;
import com.google.android.icing.proto.MaintainAnnIndexOptions;
import com.google.android.icing.proto.MaintainAnnIndexResultProto;
import com.google.android.icing.proto.OptimizeResultProto;
import com.google.android.icing.proto.PersistToDiskResultProto;
import com.google.android.icing.proto.PersistType;
import com.google.android.icing.proto.PropertyProto;
import com.google.android.icing.proto.PutDocumentRequest;
import com.google.android.icing.proto.PutResultProto;
import com.google.android.icing.proto.ReportUsageResultProto;
import com.google.android.icing.proto.ResetResultProto;
import com.google.android.icing.proto.ResultSpecProto;
import com.google.android.icing.proto.SchemaProto;
import com.google.android.icing.proto.ScoringSpecProto;
import com.google.android.icing.proto.SearchResultProto;
import com.google.android.icing.proto.SearchSpecProto;
import com.google.android.icing.proto.SetSchemaRequestProto;
import com.google.android.icing.proto.SetSchemaResultProto;
import com.google.android.icing.proto.StatusProto;
import com.google.android.icing.proto.StorageInfoResultProto;
import com.google.android.icing.proto.SuggestionResponse;
import com.google.android.icing.proto.SuggestionSpecProto;
import com.google.android.icing.proto.UsageReport;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/** Icing engine backed by the isolated storage service. */
public final class IcingSearchEngine implements IcingSearchEngineInterface {
    private static final String TAG = "IcingSearchEngine";
    private static final int GET_VM_ISOLATED_STORAGE_SERVICE_TIMEOUT_SECONDS = 5;
    private static final int GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS = 5;

    private final IcingSearchEngineOptions mOptions;
    private final IsolatedStorageServiceManager mManager;
    private final UserHandle mUserHandle;
    private final boolean mUseMigrationVm;

    /** Enforces singleton class pattern. */
    public IcingSearchEngine(
            @NonNull IsolatedStorageServiceManager manager,
            @NonNull UserHandle userHandle,
            @NonNull IcingSearchEngineOptions options) {
        this(manager, userHandle, options, /* useMigrationVm= */ false);
    }

    /** Creates an instance with a specified VM routing target. */
    public IcingSearchEngine(
            @NonNull IsolatedStorageServiceManager manager,
            @NonNull UserHandle userHandle,
            @NonNull IcingSearchEngineOptions options,
            boolean useMigrationVm) {
        Log.d(TAG, "constructing");
        mManager = Objects.requireNonNull(manager);
        mUserHandle = Objects.requireNonNull(userHandle);
        mOptions = Objects.requireNonNull(options);
        mUseMigrationVm = useMigrationVm;
        mManager.setIcingSearchEngineOptions(userHandle, options);
    }

    private Future<IIcingSearchEngine> getIcingInstanceAsync() {
        if (mUseMigrationVm) {
            return mManager.getOrCreateMigrationVmIcingInstanceAsync(mUserHandle);
        }
        return mManager.getOrCreateActiveVmIcingInstanceAsync(mUserHandle);
    }

    @Override
    public void close() {
        Log.d(TAG, "closing");
        IIcingSearchEngine vmIcingInstance = mManager.getVmIcingInstanceOrNull(mUserHandle);
        if (vmIcingInstance == null) {
            Log.w(TAG, "vm Icing instance for " + mUserHandle + "doesn't exist");
            return;
        }
        try {
            mManager.signalActivityStarts();
            vmIcingInstance.close();
            mManager.removeUserInstance(mUserHandle);
        } catch (Exception e) {
            Log.e(TAG, "failed to call close", e);
        } finally {
            mManager.signalActivityEnds();
        }
    }

    @NonNull
    @Override
    public InitializeResultProto initialize() {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;

        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.initialize(mOptions.toByteArray());
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                // We didn't successfully retrieve the vm instance. Measure the time it took to get
                // this exception.
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return InitializeResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return InitializeResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        InitializeResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        InitializeResultProto.newBuilder(),
                        status ->
                                InitializeResultProto.newBuilder()
                                        .setStatus(status));
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public SetSchemaResultProto setSchema(@NonNull SchemaProto schema) {
        return setSchema(schema, /* ignoreErrorsAndDeleteDocuments= */ false);
    }

    @NonNull
    @Override
    public SetSchemaResultProto setSchema(
            @NonNull SchemaProto schema, boolean ignoreErrorsAndDeleteDocuments) {
        byte[] input = schema.toByteArray();

        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;

        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.setSchema(input, ignoreErrorsAndDeleteDocuments);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return SetSchemaResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (OutOfMemoryError e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            Log.w(
                    TAG,
                    "Got out of memory in set schema. Request length: "
                            + input.length
                            + ", number of schema types in request: "
                            + schema.getTypesCount());
            logFreeMemoryInfo(e);

            return SetSchemaResultProto.newBuilder()
                    .setStatus(oomExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return SetSchemaResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        SetSchemaResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        SetSchemaResultProto.newBuilder(),
                        status ->
                                SetSchemaResultProto.newBuilder()
                                        .setStatus(status));
        builder.setRequestBytes(input.length);
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    /**
     * Sets the schema for the icing instance.
     *
     * @param setSchemaRequest the request proto for setting the schema.
     */
    @NonNull
    @Override
    public SetSchemaResultProto setSchemaWithRequestProto(SetSchemaRequestProto setSchemaRequest) {
        byte[] inputRequest = setSchemaRequest.toByteArray();

        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;

        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.setSchemaWithRequestProto(inputRequest);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return SetSchemaResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (OutOfMemoryError e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            // TODO: if we are still seeing issue, print VM MemAvailable as well
            Log.w(
                    TAG,
                    "Got out of memory in set schema. Request length: "
                            + inputRequest.length
                            + ", number of schema types in request: "
                            + setSchemaRequest.getSchema().getTypesCount());
            return SetSchemaResultProto.newBuilder()
                    .setStatus(oomExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return SetSchemaResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        SetSchemaResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        SetSchemaResultProto.newBuilder(),
                        status ->
                                SetSchemaResultProto.newBuilder()
                                        .setStatus(status));
        builder.setRequestBytes(inputRequest.length);
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public GetSchemaResultProto getSchema() {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;

        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.getSchema();
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return GetSchemaResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return GetSchemaResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        GetSchemaResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        GetSchemaResultProto.newBuilder(),
                        status ->
                                GetSchemaResultProto.newBuilder()
                                        .setStatus(status));
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public GetSchemaResultProto getSchemaForDatabase(@NonNull String database) {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;

        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.getSchemaForDatabase(database);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return GetSchemaResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return GetSchemaResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        GetSchemaResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        GetSchemaResultProto.newBuilder(),
                        status ->
                                GetSchemaResultProto.newBuilder()
                                        .setStatus(status));
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public GetSchemaTypeResultProto getSchemaType(@NonNull String schemaType) {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;

        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.getSchemaType(schemaType);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return GetSchemaTypeResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return GetSchemaTypeResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        GetSchemaTypeResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        GetSchemaTypeResultProto.newBuilder(),
                        status ->
                                GetSchemaTypeResultProto.newBuilder()
                                        .setStatus(status));
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public PutResultProto put(@NonNull DocumentProto document) {
        byte[] input = document.toByteArray();

        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;

        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.put(input);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return PutResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (OutOfMemoryError e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            Log.w(TAG, "Got out of memory in put. Request length: " + input.length);
            logFreeMemoryInfo(e);

            return PutResultProto.newBuilder()
                    .setStatus(oomExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return PutResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        PutResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        PutResultProto.newBuilder(),
                        status ->
                                PutResultProto.newBuilder()
                                        .setStatus(status));
        builder.setRequestBytes(input.length);
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public BatchPutResultProto batchPut(@NonNull PutDocumentRequest putDocumentRequest) {
        byte[] input = putDocumentRequest.toByteArray();

        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;

        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.batchPut(input);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return BatchPutResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (OutOfMemoryError e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            Log.w(
                    TAG,
                    "Got out of memory in batch put. Request length: "
                            + input.length
                            + ", number of documents in request: "
                            + putDocumentRequest.getDocumentsCount());
            logFreeMemoryInfo(e);

            return BatchPutResultProto.newBuilder()
                    .setStatus(oomExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return BatchPutResultProto.newBuilder()
                    // TODO(b/401245113) set status when the change is available.
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        BatchPutResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        BatchPutResultProto.newBuilder(),
                        status ->
                                BatchPutResultProto.newBuilder()
                                        // TODO(b/401245113) set status when the change is available
                                        .setStatus(status));
        builder.setRequestBytes(input.length);
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public GetResultProto get(
            @NonNull String namespace,
            @NonNull String uri,
            @NonNull GetResultSpecProto getResultSpec) {
        byte[] getResultSpecBytes = null;
        byte[] resultData = null;
        long getVmStartTimestampMillis = 0;
        long getVmEndTimestampMillis = 0;

        try {
            mManager.signalActivityStarts();
            if (getResultSpec.getNumTotalDocumentBytesToReturn()
                    > IsolatedStorageServiceManager
                            .DEFAULT_MAX_PAGE_BYTES_LIMIT_FOR_ISOLATED_STORAGE) {
                Log.w(
                        TAG,
                        "numTotalDocumentBytesToReturn was set incorrectly for GetResultSpecProto: "
                                + getResultSpec.getNumTotalDocumentBytesToReturn());
                getResultSpec =
                        getResultSpec.toBuilder()
                                .setNumTotalDocumentBytesToReturn(
                                        IsolatedStorageServiceManager
                                                .DEFAULT_MAX_PAGE_BYTES_LIMIT_FOR_ISOLATED_STORAGE)
                                .build();
            }
            getVmStartTimestampMillis = SystemClock.elapsedRealtime();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            getResultSpecBytes = getResultSpec.toByteArray();
            resultData = engine.get(namespace, uri, getResultSpecBytes);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return GetResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return GetResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        GetResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        GetResultProto.newBuilder(),
                        status ->
                                GetResultProto.newBuilder()
                                        .setStatus(status));
        builder.setRequestBytes(getResultSpecBytes.length);
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public BatchGetResultProto batchGet(@NonNull GetResultSpecProto getResultSpec) {
        BatchGetResultProto responseForTheFirstCall = null;
        // Used to rewrite the response from the 1st call if limit is reached.
        BatchGetResultProto.Builder responseBuilderIfLimitReached = null;

        int getVmLatencyMillis = 0;
        int requestBytes = 0;
        int responseBytes = 0;
        long currentGetVmStartTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            // TODO(b/401245769) this could be set directly in the caller so we don't need to do
            //  this extra toBuilder here.
            // The transaction limit for the VM is 600KB. We just use the same limit for query here.
            GetResultSpecProto.Builder requestBuilder = getResultSpec.toBuilder()
                    .setNumTotalDocumentBytesToReturn(
                            IsolatedStorageServiceManager
                                    .DEFAULT_MAX_PAGE_BYTES_LIMIT_FOR_ISOLATED_STORAGE);
            int numIdsRequested = getResultSpec.getIdsList().size();
            // tracks the previous curIndex value
            int prevIndex = 0;
            // tracks the doc position in the response being rewritten. It is being used to rewrite
            // the result
            // if we reach the limit.
            int curIndex = 0;

            // TODO(b/401245769) We can refactor this do-while with some helper functions to make
            //  the logic easier to follow.

            // We do one batchGet first, and if we see from some id we reach the limit, we will
            // call batchGet again and rewrite the response to retrieve all the docs.
            do {
                getResultSpec = requestBuilder.build();
                // requestBuilder is reused for all the batchGet so we need to clear ids here.
                requestBuilder.clearIds();

                currentGetVmStartTimestampMillis = SystemClock.elapsedRealtime();
                IIcingSearchEngine engine =
                        getIcingInstanceAsync()
                                .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                long currentGetVmEndTimestampMillis = SystemClock.elapsedRealtime();
                getVmLatencyMillis +=
                        (int) (currentGetVmEndTimestampMillis - currentGetVmStartTimestampMillis);
                currentGetVmStartTimestampMillis = 0;

                byte[] getResultSpecBytes = getResultSpec.toByteArray();
                byte[] resultData = engine.batchGet(getResultSpecBytes);
                requestBytes += getResultSpecBytes.length;
                if (resultData != null) {
                    responseBytes += resultData.length;
                }

                BatchGetResultProto.Builder response = getResponseProtoBuilderFromRawData(
                        resultData,
                        BatchGetResultProto.newBuilder(),
                        status ->
                                BatchGetResultProto.newBuilder()
                                        .setStatus(status));
                response.setGetVmLatencyMs(getVmLatencyMillis);
                List<GetResultProto> getResultProtoList = response.getGetResultProtosList();

                if (responseForTheFirstCall == null) {
                    responseForTheFirstCall = response.build();
                }

                // This flag is set when we see the first ABORTED to indicate for the current
                // batchGet, we can't get all the documents out due to reaching the limit
                // Right now in Icing, if we hit the limit, we will fail the remaining ids.
                // So we don't need to check the status code for the rest of the results if
                // this flag is true.
                boolean limitReached = false;
                prevIndex = curIndex; // saves the previous position.
                // TODO(b/401245769) We can set a different status code to indicate we reach
                //  the limit and should retry to avoid entering this loop unnecessarily.
                for (int i = 0; i < getResultProtoList.size(); ++i) {
                    GetResultProto getResultProto = getResultProtoList.get(i);
                    if (!limitReached
                            && getResultProto.getStatus().getCode() != StatusProto.Code.ABORTED) {
                        if (responseBuilderIfLimitReached != null) {
                            // This is not the 1st call so we need to rewrite the result for
                            // curIndex.
                            responseBuilderIfLimitReached.setGetResultProtos(curIndex,
                                    getResultProto);
                        }
                        // Advance the index in the final result as we won't retry for
                        // the current id.
                        ++curIndex;
                    } else {
                        //
                        // We hit the limit and need to retry.
                        //
                        if (responseBuilderIfLimitReached == null) {
                            // This is the first call. Create response builder from the 1st call.
                            responseBuilderIfLimitReached = responseForTheFirstCall.toBuilder();
                        }
                        limitReached = true;
                        requestBuilder.addIds(getResultProto.getUri());
                    }
                }

                // We exit if
                // 1) we have gotten all the docs we need out(curIndex == requestIdsSize).
                // OR
                // 2) curIndex is not changed(prevIndex == curIndex).
                // It means somehow we get stuck. It could be the asked doc size is always bigger
                // than the limit set. In this case, we should just exit.
            } while (curIndex < numIdsRequested && prevIndex < curIndex);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (currentGetVmStartTimestampMillis != 0) {
                getVmLatencyMillis +=
                        (int) (SystemClock.elapsedRealtime() - currentGetVmStartTimestampMillis);
            }
            return BatchGetResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(getVmLatencyMillis)
                    .build();
        } catch (RemoteException e) {
            return BatchGetResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(getVmLatencyMillis)
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        if (responseBuilderIfLimitReached == null) {
            // We didn't reach the limit.
            return responseForTheFirstCall.toBuilder()
                    .setRequestBytes(requestBytes)
                    .setResponseBytes(responseBytes)
                    .build();
        }
        return responseBuilderIfLimitReached
                .setRequestBytes(requestBytes)
                .setResponseBytes(responseBytes)
                .setGetVmLatencyMs(getVmLatencyMillis)
                .build();
    }

    @NonNull
    @Override
    public ReportUsageResultProto reportUsage(@NonNull UsageReport usageReport) {
        byte[] usageReportBytes = null;
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;

        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            usageReportBytes = usageReport.toByteArray();
            resultData = engine.reportUsage(usageReportBytes);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return ReportUsageResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return ReportUsageResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        ReportUsageResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        ReportUsageResultProto.newBuilder(),
                        status ->
                                ReportUsageResultProto.newBuilder()
                                        .setStatus(status));
        builder.setRequestBytes(usageReportBytes.length);
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public GetAllNamespacesResultProto getAllNamespaces() {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;

        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.getAllNamespaces();
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return GetAllNamespacesResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return GetAllNamespacesResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        GetAllNamespacesResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        GetAllNamespacesResultProto.newBuilder(),
                        status ->
                                GetAllNamespacesResultProto.newBuilder()
                                        .setStatus(status));
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public SearchResultProto search(
            @NonNull SearchSpecProto searchSpec,
            @NonNull ScoringSpecProto scoringSpec,
            @NonNull ResultSpecProto resultSpec) {
        int requestSize = 0;
        byte[] resultData = null;
        long getVmStartTimestampMillis = 0;
        long getVmEndTimestampMillis = 0;

        try {
            mManager.signalActivityStarts();
            if (resultSpec.getNumTotalBytesPerPageThreshold()
                    > IsolatedStorageServiceManager
                            .DEFAULT_MAX_PAGE_BYTES_LIMIT_FOR_ISOLATED_STORAGE) {
                Log.w(
                        TAG,
                        "numTotalBytesPerPageThreshold was set incorrectly for ResultSpecProto: "
                                + resultSpec.getNumTotalBytesPerPageThreshold());
                resultSpec =
                        resultSpec.toBuilder()
                                .setNumTotalBytesPerPageThreshold(
                                        IsolatedStorageServiceManager
                                                .DEFAULT_MAX_PAGE_BYTES_LIMIT_FOR_ISOLATED_STORAGE)
                                .build();
            }

            getVmStartTimestampMillis = SystemClock.elapsedRealtime();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            byte[] searchSpecBytes = searchSpec.toByteArray();
            byte[] scoringSpecBytes = scoringSpec.toByteArray();
            byte[] resultSpecBytes = resultSpec.toByteArray();
            requestSize = searchSpecBytes.length + scoringSpecBytes.length + resultSpecBytes.length;

            resultData = engine.search(searchSpecBytes, scoringSpecBytes, resultSpecBytes);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return SearchResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (OutOfMemoryError e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            Log.w(TAG, "Got out of memory in search with requested page size="
                    + resultSpec.getNumTotalBytesPerPageThreshold());
            logFreeMemoryInfo(e);
            return SearchResultProto.newBuilder()
                    .setStatus(oomExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return SearchResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        SearchResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        SearchResultProto.newBuilder(),
                        status ->
                                SearchResultProto.newBuilder()
                                        .setStatus(status));
        builder.setRequestBytes(requestSize);
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public SearchResultProto getNextPage(long nextPageToken) {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;

        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.getNextPage(nextPageToken);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return SearchResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (OutOfMemoryError e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            Log.w(TAG, "Got out of memory in getNextPage");
            logFreeMemoryInfo(e);
            return SearchResultProto.newBuilder()
                    .setStatus(oomExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return SearchResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        SearchResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        SearchResultProto.newBuilder(),
                        status ->
                                SearchResultProto.newBuilder()
                                        .setStatus(status));
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public SearchResultProto getNextPage(@NonNull GetNextPageRequestProto getNextPageRequest) {
        byte[] inputRequest = getNextPageRequest.toByteArray();

        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.getNextPageWithRequestProto(inputRequest);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return SearchResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (OutOfMemoryError e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            Log.w(TAG, "Got out of memory in getNextPage");
            logFreeMemoryInfo(e);

            return SearchResultProto.newBuilder()
                    .setStatus(oomExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return SearchResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        SearchResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        SearchResultProto.newBuilder(),
                        status ->
                                SearchResultProto.newBuilder()
                                        .setStatus(status));
        builder.setRequestBytes(inputRequest.length);
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @Override
    public void invalidateNextPageToken(long nextPageToken) {
        try {
            mManager.signalActivityStarts();
            getIcingInstanceAsync()
                    .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .invalidateNextPageToken(nextPageToken);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            Log.e(TAG, "failed to get VM icing instance", e);
        } catch (RemoteException e) {
            Log.e(TAG, "failed to call invalidateNextPageToken", e);
        } finally {
            mManager.signalActivityEnds();
        }
    }

    @NonNull
    @Override
    public HandleExpiredDocumentsResultProto handleExpiredDocuments() {
        byte[] resultData;
        long getVmStartTimestampMillis = System.currentTimeMillis();
        try {
            mManager.signalActivityStarts();
            resultData =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            .handleExpiredDocuments();
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            return HandleExpiredDocumentsResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .build();
        } catch (OutOfMemoryError e) {
            Log.w(TAG, "Got out of memory in handleExpiredDocuments");
            logFreeMemoryInfo(e);

            return HandleExpiredDocumentsResultProto.newBuilder()
                    .setStatus(oomExceptionStatus(e))
                    .build();
        } catch (RemoteException e) {
            return HandleExpiredDocumentsResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        HandleExpiredDocumentsResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        HandleExpiredDocumentsResultProto.newBuilder(),
                        status -> HandleExpiredDocumentsResultProto.newBuilder().setStatus(status));
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder.build();
    }

    @NonNull
    @Override
    public MaintainAnnIndexResultProto maintainAnnIndex(@NonNull MaintainAnnIndexOptions options) {
        byte[] optionsBytes = null;
        byte[] resultData;
        long getVmStartTimestampMillis = System.currentTimeMillis();
        try {
            mManager.signalActivityStarts();
            optionsBytes = options.toByteArray();
            resultData =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            .maintainAnnIndex(optionsBytes);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            return MaintainAnnIndexResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .build();
        } catch (OutOfMemoryError e) {
            Log.w(TAG, "Got out of memory in maintainAnnIndex");
            logFreeMemoryInfo(e);

            return MaintainAnnIndexResultProto.newBuilder()
                    .setStatus(oomExceptionStatus(e))
                    .build();
        } catch (RemoteException e) {
            return MaintainAnnIndexResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        MaintainAnnIndexResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        MaintainAnnIndexResultProto.newBuilder(),
                        status -> MaintainAnnIndexResultProto.newBuilder().setStatus(status));
        builder.setRequestBytes(optionsBytes.length);
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder.build();
    }

    @NonNull
    @Override
    public BlobProto openWriteBlob(@NonNull PropertyProto.BlobHandleProto blobHandle) {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.openWriteBlob(blobHandle.toByteArray());
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return BlobProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return BlobProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        BlobProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        BlobProto.newBuilder(),
                        status ->
                                BlobProto.newBuilder()
                                        .setStatus(status));
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public BlobProto removeBlob(@NonNull PropertyProto.BlobHandleProto blobHandle) {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.removeBlob(blobHandle.toByteArray());
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return BlobProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return BlobProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        BlobProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        BlobProto.newBuilder(),
                        status ->
                                BlobProto.newBuilder()
                                        .setStatus(status));
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public BlobProto openReadBlob(@NonNull PropertyProto.BlobHandleProto blobHandle) {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.openReadBlob(blobHandle.toByteArray());
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return BlobProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return BlobProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        BlobProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        BlobProto.newBuilder(),
                        status ->
                                BlobProto.newBuilder()
                                        .setStatus(status));
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public BlobProto commitBlob(@NonNull PropertyProto.BlobHandleProto blobHandle) {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.commitBlob(blobHandle.toByteArray());
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return BlobProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return BlobProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        BlobProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        BlobProto.newBuilder(),
                        status ->
                                BlobProto.newBuilder()
                                        .setStatus(status));
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public BlobProto getAllBlobInfos() {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine icingInstance =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            resultData = icingInstance.getAllBlobInfos();
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return BlobProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return BlobProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        BlobProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        BlobProto.newBuilder(),
                        status ->
                                BlobProto.newBuilder()
                                        .setStatus(status));
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public BlobProto putBlobInfos(BlobProto blobProto) {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine icingInstance =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            if (blobProto.getSerializedSize()
                    <= ServiceAppSearchConfig.DEFAULT_LIMIT_CONFIG_MAX_DOCUMENT_SIZE_BYTES) {
                resultData = icingInstance.putBlobInfos(blobProto.toByteArray());
            } else {
                // The blobProto is too large, we need to break it into smaller chunks.
                BlobProto.Builder currentChunkBuilder =
                        BlobProto.newBuilder()
                                .setStatus(blobProto.getStatus())
                                .setFileDescriptor(blobProto.getFileDescriptor())
                                .setFileName(blobProto.getFileName())
                                .setGetVmLatencyMs(blobProto.getGetVmLatencyMs());

                int initialChunkSize = currentChunkBuilder.build().getSerializedSize();
                int currentChunkSize = initialChunkSize;
                for (BlobInfoProto blobInfoProto : blobProto.getBlobInfoProtosList()) {
                    int currentBlobInfoSize = blobInfoProto.getSerializedSize();
                    currentChunkSize += currentBlobInfoSize;
                    if (currentChunkSize
                            > ServiceAppSearchConfig.DEFAULT_LIMIT_CONFIG_MAX_DOCUMENT_SIZE_BYTES) {
                        BlobProto chunkToSend = currentChunkBuilder.build();
                        if (chunkToSend.getBlobInfoProtosCount() > 0) {
                            resultData = icingInstance.putBlobInfos(chunkToSend.toByteArray());
                        }

                        // Start a new chunk with the proto that was too large for the previous one.
                        currentChunkBuilder =
                                BlobProto.newBuilder()
                                        .setStatus(blobProto.getStatus())
                                        .setFileDescriptor(blobProto.getFileDescriptor())
                                        .setFileName(blobProto.getFileName())
                                        .setGetVmLatencyMs(blobProto.getGetVmLatencyMs());
                        currentChunkSize = initialChunkSize + currentBlobInfoSize;
                    }

                    currentChunkBuilder.addBlobInfoProtos(blobInfoProto);
                }

                BlobProto lastChunk = currentChunkBuilder.build();
                if (lastChunk.getBlobInfoProtosCount() > 0) {
                    resultData = icingInstance.putBlobInfos(lastChunk.toByteArray());
                }
            }
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return BlobProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return BlobProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        BlobProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        BlobProto.newBuilder(),
                        status ->
                                BlobProto.newBuilder()
                                        .setStatus(status));
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public DeleteResultProto delete(@NonNull String namespace, @NonNull String uri) {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.deleteDoc(namespace, uri);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return DeleteResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return DeleteResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        DeleteResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        DeleteResultProto.newBuilder(),
                        status ->
                                DeleteResultProto.newBuilder()
                                        .setStatus(status));
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public SuggestionResponse searchSuggestions(@NonNull SuggestionSpecProto suggestionSpec) {
        byte[] suggestionSpecBytes = null;
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            suggestionSpecBytes = suggestionSpec.toByteArray();
            resultData = engine.searchSuggestions(suggestionSpecBytes);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return SuggestionResponse.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return SuggestionResponse.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        SuggestionResponse.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        SuggestionResponse.newBuilder(),
                        status ->
                                SuggestionResponse.newBuilder()
                                        .setStatus(status));
        builder.setRequestBytes(suggestionSpecBytes.length);
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public DeleteByNamespaceResultProto deleteByNamespace(@NonNull String namespace) {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.deleteByNamespace(namespace);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return DeleteByNamespaceResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return DeleteByNamespaceResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        DeleteByNamespaceResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        DeleteByNamespaceResultProto.newBuilder(),
                        status ->
                                DeleteByNamespaceResultProto.newBuilder()
                                        .setStatus(status));
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public DeleteBySchemaTypeResultProto deleteBySchemaType(@NonNull String schemaType) {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.deleteBySchemaType(schemaType);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return DeleteBySchemaTypeResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return DeleteBySchemaTypeResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        DeleteBySchemaTypeResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        DeleteBySchemaTypeResultProto.newBuilder(),
                        status ->
                                DeleteBySchemaTypeResultProto.newBuilder()
                                        .setStatus(status));
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public DeleteByQueryResultProto deleteByQuery(@NonNull SearchSpecProto searchSpec) {
        byte[] searchSpecBytes = null;
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            searchSpecBytes = searchSpec.toByteArray();
            resultData =
                    engine.deleteByQuery(searchSpecBytes, /* returnDeletedDocumentInfo= */ false);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return DeleteByQueryResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (OutOfMemoryError e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            Log.w(TAG, "Got out of memory in deleteByQuery without document info.");
            logFreeMemoryInfo(e);
            return DeleteByQueryResultProto.newBuilder()
                    .setStatus(oomExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return DeleteByQueryResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        DeleteByQueryResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        DeleteByQueryResultProto.newBuilder(),
                        status ->
                                DeleteByQueryResultProto.newBuilder()
                                        .setStatus(status));
        builder.setRequestBytes(searchSpecBytes.length);
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public DeleteByQueryResultProto deleteByQuery(
            @NonNull SearchSpecProto searchSpec, boolean returnDeletedDocumentInfo) {
        byte[] searchSpecBytes = null;
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            searchSpecBytes = searchSpec.toByteArray();
            resultData = engine.deleteByQuery(searchSpecBytes, returnDeletedDocumentInfo);
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return DeleteByQueryResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (OutOfMemoryError e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            Log.w(TAG, "Got out of memory in deleteByQuery with document info.");
            logFreeMemoryInfo(e);
            return DeleteByQueryResultProto.newBuilder()
                    .setStatus(oomExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return DeleteByQueryResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        DeleteByQueryResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        DeleteByQueryResultProto.newBuilder(),
                        status ->
                                DeleteByQueryResultProto.newBuilder()
                                        .setStatus(status));
        builder.setRequestBytes(searchSpecBytes.length);
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public PersistToDiskResultProto persistToDisk(@NonNull PersistType.Code persistTypeCode) {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.persistToDisk(persistTypeCode.getNumber());
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return PersistToDiskResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return PersistToDiskResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        PersistToDiskResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        PersistToDiskResultProto.newBuilder(),
                        status ->
                                PersistToDiskResultProto.newBuilder()
                                        .setStatus(status));
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public OptimizeResultProto optimize() {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.optimize();
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return OptimizeResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return OptimizeResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        OptimizeResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        OptimizeResultProto.newBuilder(),
                        status ->
                                OptimizeResultProto.newBuilder()
                                        .setStatus(status));
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public GetOptimizeInfoResultProto getOptimizeInfo() {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.getOptimizeInfo();
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return GetOptimizeInfoResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return GetOptimizeInfoResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        GetOptimizeInfoResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        GetOptimizeInfoResultProto.newBuilder(),
                        status ->
                                GetOptimizeInfoResultProto.newBuilder()
                                        .setStatus(status));
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public StorageInfoResultProto getStorageInfo() {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.getStorageInfo();
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return StorageInfoResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return StorageInfoResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        StorageInfoResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        StorageInfoResultProto.newBuilder(),
                        status ->
                                StorageInfoResultProto.newBuilder()
                                        .setStatus(status));
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public DebugInfoResultProto getDebugInfo(@NonNull DebugInfoVerbosity.Code verbosity) {
        byte[] resultData;
        try {
            mManager.signalActivityStarts();
            resultData =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            .getDebugInfo(verbosity.getNumber());
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            return DebugInfoResultProto.newBuilder().setStatus(futureGetFailureStatus(e)).build();
        } catch (RemoteException e) {
            return DebugInfoResultProto.newBuilder().setStatus(remoteExceptionStatus(e)).build();
        } finally {
            mManager.signalActivityEnds();
        }

        DebugInfoResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        DebugInfoResultProto.newBuilder(),
                        status -> DebugInfoResultProto.newBuilder().setStatus(status));
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder.build();
    }

    @NonNull
    @Override
    public ResetResultProto reset() {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.reset();
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return ResetResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return ResetResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        ResetResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        ResetResultProto.newBuilder(),
                        status ->
                                ResetResultProto.newBuilder()
                                        .setStatus(status));
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    @NonNull
    @Override
    public ResetResultProto clearAndDestroy() {
        byte[] resultData = null;
        long getVmStartTimestampMillis = SystemClock.elapsedRealtime();
        long getVmEndTimestampMillis = 0;
        try {
            mManager.signalActivityStarts();
            IIcingSearchEngine engine =
                    getIcingInstanceAsync()
                            .get(GET_VM_ICING_INSTANCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            getVmEndTimestampMillis = SystemClock.elapsedRealtime();

            resultData = engine.clearAndDestroy();
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            if (getVmEndTimestampMillis == 0) {
                getVmEndTimestampMillis = SystemClock.elapsedRealtime();
            }
            return ResetResultProto.newBuilder()
                    .setStatus(futureGetFailureStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } catch (RemoteException e) {
            return ResetResultProto.newBuilder()
                    .setStatus(remoteExceptionStatus(e))
                    .setGetVmLatencyMs(
                            (int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                    .build();
        } finally {
            mManager.signalActivityEnds();
        }

        mManager.removeUserInstance(mUserHandle);
        ResetResultProto.Builder builder =
                getResponseProtoBuilderFromRawData(
                        resultData,
                        ResetResultProto.newBuilder(),
                        status ->
                                ResetResultProto.newBuilder()
                                        .setStatus(status));
        if (resultData != null) {
            builder.setResponseBytes(resultData.length);
        }
        return builder
                .setGetVmLatencyMs((int) (getVmEndTimestampMillis - getVmStartTimestampMillis))
                .build();
    }

    private static @NonNull <B extends MessageLite.Builder> B getResponseProtoBuilderFromRawData(
            @Nullable byte[] result,
            @NonNull B builder,
            @NonNull Function<StatusProto, B> createResponseWithStatus) {
        if (result == null) {
            return builder;
        }

        try {
            builder.mergeFrom(result);
        } catch (InvalidProtocolBufferException e) {
            return createResponseWithStatus.apply(protoParseFailureStatus(e));
        }

        return builder;
    }

    private static @NonNull <M extends MessageLite> M parseData(
            @NonNull M defaultInstance, @NonNull byte[] data)
            throws InvalidProtocolBufferException {
        @SuppressWarnings("unchecked") // valid by protobuf contract
        Parser<M> parser = (Parser<M>) defaultInstance.getParserForType();
        return parser.parseFrom(data);
    }

    private @NonNull StatusProto futureGetFailureStatus(@NonNull Exception e) {
        String message;
        if (mManager.isReconnecting()) {
            Log.w(TAG, "Reconnecting to isolated storage service", e);
            message = "reconnecting to isolated storage service, please wait and retry";
        } else {
            Log.w(TAG, "Failed to get future result", e);
            message = "vm isolated storage service/icing is not available: " + e.getMessage();
        }
        return StatusProto.newBuilder()
                .setCode(StatusProto.Code.UNAVAILABLE)
                .setMessage(message)
                .build();
    }

    private @NonNull StatusProto remoteExceptionStatus(@NonNull RemoteException e) {
        String message;
        if (mManager.isReconnecting() && e instanceof DeadObjectException) {
            Log.w(TAG, "Reconnecting to isolated storage service", e);
            message = "reconnecting to isolated storage service, please wait and retry";
        } else {
            Log.w(TAG, "Failed to call isolated storage service via binder", e);
            message = "failed to call isolated storage service via binder: " + e.getMessage();
        }
        return StatusProto.newBuilder()
                .setCode(StatusProto.Code.UNAVAILABLE)
                .setMessage(message)
                .build();
    }

    private static @NonNull StatusProto oomExceptionStatus(@NonNull OutOfMemoryError e) {
        Log.w(TAG, "Encountered OOM in midst of binder transaction", e);
        // TODO(b/404210068): Add a different error code to distinguish these failures.
        return StatusProto.newBuilder()
                .setCode(StatusProto.Code.UNKNOWN)
                .setMessage("Ran out of memory when allocating request: " + e.getMessage())
                .build();
    }

    private static @NonNull StatusProto protoParseFailureStatus(@NonNull Exception e) {
        Log.w(TAG, "Failed to parse proto data", e);
        return StatusProto.newBuilder()
                .setCode(StatusProto.Code.INTERNAL)
                .setMessage("failed to parse proto data: " + e.getMessage())
                .build();
    }

    /**
     * Helper function to get and print the amount of free RAM in KB. {@code -1} will be printed if
     * failing to get the number.
     */
    private void logFreeMemoryInfo(@Nullable OutOfMemoryError oomError) {
        long deviceFreeMemoryKb = -1;
        try {
            MemInfoReader memInfo = new MemInfoReader();
            deviceFreeMemoryKb = memInfo.getFreeSizeKb();
        } catch (Error e) {
            Log.w(TAG, "Unable to get device free memory size from /proc/meminfo due to error", e);
        } catch (Exception e) {
            Log.w(TAG, "Unable to get device free memory size from /proc/meminfo", e);
        }

        long jvmFreeMemoryKb = -1;
        try {
            jvmFreeMemoryKb = Runtime.getRuntime().freeMemory() / 1024;
        } catch (Error e) {
            Log.w(TAG, "Unable to get jvm free memory size due to error", e);
        }

        long vmIsolatedStorageFreeMemoryKb = -1;
        try {
            vmIsolatedStorageFreeMemoryKb =
                    mManager.getVmIsolatedStorageServiceAsync()
                            .get(GET_VM_ISOLATED_STORAGE_SERVICE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            .getAvailableMemory();
        } catch (ExecutionException | InterruptedException | TimeoutException e) {
            LogUtil.criticalError(TAG, "Unable to get vm isolated storage service", e);
        } catch (RemoteException e) {
            LogUtil.criticalError(TAG, "Unable to get vm isolated storage free memory size", e);
        } catch (OutOfMemoryError e) {
            LogUtil.criticalError(
                    TAG, "Unable to get vm isolated storage free memory size due to OOM error", e);
        } catch (Error e) {
            LogUtil.criticalError(
                    TAG, "Unable to get vm isolated storage free memory size due to error", e);
        }

        LogUtil.criticalError(
                TAG,
                "Android device free memory (from /proc/meminfo): "
                        + deviceFreeMemoryKb
                        + " KB, Android JVM free memory (from Runtime): "
                        + jvmFreeMemoryKb
                        + " KB, VM isolated storage free memory: "
                        + vmIsolatedStorageFreeMemoryKb
                        + " KB.",
                oomError);
    }
}
