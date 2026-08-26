/*
 * Copyright (C) 2024 The Android Open Source Project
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
package com.android.server.appsearch.sync;

import android.annotation.NonNull;
import android.annotation.WorkerThread;
import android.app.appsearch.AppSearchBatchResult;
import android.app.appsearch.AppSearchManager;
import android.app.appsearch.AppSearchResult;
import android.app.appsearch.AppSearchSession;
import android.app.appsearch.PutDocumentsRequest;
import android.app.appsearch.RemoveByDocumentIdRequest;
import android.app.appsearch.SearchSpec;
import android.app.appsearch.SetSchemaRequest;
import android.app.appsearch.SetSchemaResponse;
import android.app.appsearch.exceptions.AppSearchException;

import com.android.internal.annotations.GuardedBy;

import java.util.Objects;
import java.util.concurrent.Executor;

public class SyncAppSearchSessionImpl extends SyncAppSearchBase implements SyncAppSearchSession {
    @GuardedBy("mSessionLock")
    private volatile AppSearchSession mSession;

    @GuardedBy("mSessionLock")
    private boolean mIsClosed = false;

    private final AppSearchManager.SearchContext mSearchContext;
    private final AppSearchManager mAppSearchManager;

    public SyncAppSearchSessionImpl(
            @NonNull AppSearchManager appSearchManager,
            @NonNull AppSearchManager.SearchContext searchContext,
            @NonNull Executor executor) {
        super(Objects.requireNonNull(executor));
        mAppSearchManager = Objects.requireNonNull(appSearchManager);
        mSearchContext = Objects.requireNonNull(searchContext);
    }

    /**
     * Initializes the {@link AppSearchSession}. Only one AppSearchSession will be created per
     * {@link SyncAppSearchSessionImpl}.
     *
     * @throws AppSearchException if unable to initialize the {@link AppSearchSession}.
     */
    @WorkerThread
    private void ensureSessionInitialized() throws AppSearchException {
        synchronized (mSessionLock) {
            if (mIsClosed) {
                throw new AppSearchException(
                        AppSearchResult.RESULT_INTERNAL_ERROR, "Session is closed.");
            }
            if (mSession != null) {
                return;
            }
        }
        AppSearchSession session =
                executeAppSearchResultOperation(
                        resultHandler ->
                                mAppSearchManager.createSearchSession(
                                        mSearchContext, mExecutor, resultHandler));

        synchronized (mSessionLock) {
            if (mIsClosed) {
                session.close();
                throw new AppSearchException(
                        AppSearchResult.RESULT_INTERNAL_ERROR,
                        "Session was closed during initialization.");
            }
            if (mSession == null) {
                mSession = session;
            } else {
                session.close();
            }
        }
    }

    /**
     * Searches with a query and {@link SearchSpec}. Initializes the {@link AppSearchSession} if it
     * hasn't been initialized already.
     */
    @Override
    @NonNull
    @WorkerThread
    public SyncSearchResults search(@NonNull String query, @NonNull SearchSpec searchSpec)
            throws AppSearchException {
        Objects.requireNonNull(query);
        Objects.requireNonNull(searchSpec);
        ensureSessionInitialized();
        synchronized (mSessionLock) {
            if (mIsClosed || mSession == null) {
                throw new AppSearchException(
                        AppSearchResult.RESULT_INTERNAL_ERROR, "Session is closed.");
            }
            return new SyncSearchResultsImpl(mSession.search(query, searchSpec), mExecutor);
        }
    }

    /**
     * Sets schemas into AppSearch. Initializes the {@link AppSearchSession} if it hasn't been
     * initialized already.
     */
    @Override
    @NonNull
    @WorkerThread
    public SetSchemaResponse setSchema(@NonNull SetSchemaRequest setSchemaRequest)
            throws AppSearchException {
        Objects.requireNonNull(setSchemaRequest);
        ensureSessionInitialized();
        return executeAppSearchResultOperation(
                resultHandler -> {
                    AppSearchSession session;
                    synchronized (mSessionLock) {
                        if (mIsClosed || mSession == null) {
                            throw new IllegalStateException("Session is closed.");
                        }
                        session = mSession;
                    }
                    session.setSchema(setSchemaRequest, mExecutor, mExecutor, resultHandler);
                });
    }

    /**
     * Puts documents into AppSearch. Initializes the {@link AppSearchSession} if it hasn't been
     * initialized already.
     */
    @Override
    @NonNull
    @WorkerThread
    public AppSearchBatchResult<String, Void> put(@NonNull PutDocumentsRequest request)
            throws AppSearchException {
        Objects.requireNonNull(request);
        ensureSessionInitialized();
        // Put involves an AppSearchBatchResult, so it can't be simplified through
        // executeAppSearchResultOperation. Instead we use executeAppSearchBatchResultOperation.
        return executeAppSearchBatchResultOperation(
                resultHandler -> {
                    AppSearchSession session;
                    synchronized (mSessionLock) {
                        if (mIsClosed || mSession == null) {
                            throw new IllegalStateException("Session is closed.");
                        }
                        session = mSession;
                    }
                    session.put(request, mExecutor, resultHandler);
                });
    }

    /**
     * Removes documents from AppSearch. Initializes the {@link AppSearchSession} if it hasn't been
     * initialized already.
     */
    @Override
    @NonNull
    @WorkerThread
    public Void remove(@NonNull String queryExpression, @NonNull SearchSpec searchSpec)
            throws AppSearchException {
        Objects.requireNonNull(queryExpression);
        Objects.requireNonNull(searchSpec);
        ensureSessionInitialized();
        return executeAppSearchResultOperation(
                resultHandler -> {
                    AppSearchSession session;
                    synchronized (mSessionLock) {
                        if (mIsClosed || mSession == null) {
                            throw new IllegalStateException("Session is closed.");
                        }
                        session = mSession;
                    }
                    session.remove(queryExpression, searchSpec, mExecutor, resultHandler);
                });
    }

    /**
     * Removes documents from AppSearch using a list of ids. Initializes the {@link
     * AppSearchSession} if it hasn't been initialized already.
     */
    @Override
    @NonNull
    @WorkerThread
    public AppSearchBatchResult<String, Void> remove(@NonNull RemoveByDocumentIdRequest request)
            throws AppSearchException {
        Objects.requireNonNull(request);
        ensureSessionInitialized();
        return executeAppSearchBatchResultOperation(
                resultHandler -> {
                    AppSearchSession session;
                    synchronized (mSessionLock) {
                        if (mIsClosed || mSession == null) {
                            throw new IllegalStateException("Session is closed.");
                        }
                        session = mSession;
                    }
                    session.remove(request, mExecutor, resultHandler);
                });
    }

    // Not asynchronous but it's necessary to be able to close the session
    @Override
    public void close() {
        synchronized (mSessionLock) {
            mIsClosed = true;
            if (mSession != null) {
                mSession.close();
                mSession = null;
            }
        }
    }
}
