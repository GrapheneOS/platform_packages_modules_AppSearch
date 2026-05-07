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
// @exportToGMSCore:skipFile()
package com.android.server.appsearch.visibilitystore.appfunctions;

import static android.os.allowlist.AllowlistManager.RESPONSE_STATUS_ERROR_INVALID_REQUEST;
import static android.os.allowlist.AllowlistManager.RESPONSE_STATUS_ERROR_NETWORK;
import static android.os.allowlist.AllowlistManager.RESPONSE_STATUS_ERROR_PROVIDER;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.annotation.RequiresApi;
import android.annotation.RequiresPermission;
import android.annotation.SuppressLint;
import android.app.appsearch.AppSearchEnvironmentFactory;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SignedPackage;
import android.content.pm.SigningInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.UserHandle;
import android.os.allowlist.AllowlistManager;
import android.os.allowlist.AllowlistRequest;
import android.os.allowlist.AllowlistResponse;
import android.os.allowlist.SignedPackageMultiMap;
import android.util.ArraySet;
import android.util.LruCache;
import android.util.Slog;

import com.android.internal.annotations.GuardedBy;
import com.android.internal.annotations.VisibleForTesting;
import com.android.modules.utils.AndroidFuture;
import com.android.modules.utils.BackgroundThread;

import com.android.server.appsearch.AppSearchComponentFactory;
import com.android.server.appsearch.ServiceAppSearchConfig;
import java.io.PrintWriter;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * Implementation of {@link AppFunctionAllowlistReader} to read allowlist from system service.
 *
 * <p>Forked from
 * frameworks/base/services/appfunctions/java/com/android/server/appfunctions/allowlist/SystemAppFunctionAllowlistReader.java
 */
@RequiresApi(Build.VERSION_CODES.CINNAMON_BUN)
public class AppSearchAppFunctionAllowlistReader implements AppFunctionAllowlistReader {
    private static final String TAG = "AppSearchAppFunctionAllowlistReader";
    private static final boolean DEBUG = Build.TYPE.equals("eng");
    private static final String WILDCARD_PACKAGE_NAME = "*";

    private static AppSearchAppFunctionAllowlistReader sInstance = null;

    private final Object mCacheLock = new Object();

    @GuardedBy("mCacheLock")
    private final LruCache<SignedPackage, ArraySet<String>> mCache;

    private final Object mListenerLock = new Object();

    @GuardedBy("mListenerLock")
    private OnAllowlistChangedListener mOnAllowlistChangedListener = null;

    private final Executor mThreadExecutor;

    private final Executor mBackgroundExecutor;

    @VisibleForTesting
    public AppSearchAppFunctionAllowlistReader(
            int appFunctionAllowlistCacheSize,
            @NonNull Executor threadExecutor,
            @NonNull Executor backgroundExecutor) {
        mCache = new LruCache<>(appFunctionAllowlistCacheSize);
        mThreadExecutor = Objects.requireNonNull(threadExecutor);
        mBackgroundExecutor = Objects.requireNonNull(backgroundExecutor);
    }

    /**
     * Purge the cache.
     *
     * <p>This should only be used by shell command for testing.
     */
    public void purgeCache() {
        synchronized (mCacheLock) {
            mCache.evictAll();
        }
    }

    @Override
    @NonNull
    @RequiresPermission(android.Manifest.permission.QUERY_ALLOWLIST)
    public CompletableFuture<Boolean> isAllowlisted(
            @NonNull Context userContext,
            @NonNull String agentPackageName,
            @NonNull String targetPackageName) {
        if (agentPackageName.equals(targetPackageName)) {
            // Interaction with the app's own AppFunction is implicitly allowed.
            return AndroidFuture.completedFuture(true);
        }

        PackageInfo agentPackageInfo = getPackageInfo(agentPackageName, userContext);
        if (agentPackageInfo == null) {
            return AndroidFuture.completedFuture(false);
        }

        byte[] agentLatestCertificate = getLatestCertificateDigest(agentPackageInfo);
        if (agentLatestCertificate == null) {
            return AndroidFuture.completedFuture(false);
        }
        SignedPackage agentSignedPackage =
                new SignedPackage(
                        agentPackageName, computeSha256DigestBytes(agentLatestCertificate));

        maybeStartAllowlistListener(userContext);
        return getValidTargetPackages(userContext, agentSignedPackage)
                .thenApply(
                        (allowlistTargets) -> {
                            if (DEBUG) {
                                Slog.d(
                                        TAG,
                                        "Allowlist targets for "
                                                + agentPackageName
                                                + " in user "
                                                + userContext.getUser().getIdentifier()
                                                + " are: "
                                                + allowlistTargets.toString());
                            }
                            if (allowlistTargets.contains(WILDCARD_PACKAGE_NAME)) {
                                return true;
                            }
                            return allowlistTargets.contains(targetPackageName);
                        })
                .exceptionally(
                        (exception) -> {
                            Slog.w(
                                    TAG,
                                    "Fail to validate allowlist for "
                                            + agentPackageName
                                            + " to "
                                            + targetPackageName
                                            + " in user "
                                            + userContext.getUser().getIdentifier(),
                                    exception);
                            if (exception instanceof AllowlistResponseException) {
                                int status = ((AllowlistResponseException) exception).getStatus();
                                if (status == RESPONSE_STATUS_ERROR_PROVIDER
                                        || status == RESPONSE_STATUS_ERROR_INVALID_REQUEST
                                        || status == RESPONSE_STATUS_ERROR_NETWORK) {
                                    return true;
                                }
                            }
                            return false;
                        });
    }

    @RequiresPermission(android.Manifest.permission.QUERY_ALLOWLIST)
    private void maybeStartAllowlistListener(@NonNull Context context) {
        synchronized (mListenerLock) {
            if (mOnAllowlistChangedListener != null) {
                return;
            }
            mOnAllowlistChangedListener = new OnAllowlistChangedListener(context);
        }
        Bundle requestData = new Bundle();
        requestData.putBoolean(AllowlistManager.REQUEST_KEY_INSTALLED_PACKAGES_ONLY, true);
        AllowlistRequest request =
                new AllowlistRequest(AllowlistManager.ALLOWLIST_ID_APP_FUNCTION, requestData);

        if (DEBUG) {
            Slog.d(TAG, "Start allowlist listener");
        }
        synchronized (mListenerLock) {
            getAllowlistManager(context)
                    .addOnAllowlistChangedListener(
                            request, mBackgroundExecutor, mOnAllowlistChangedListener);
        }
    }

    @NonNull
    private AllowlistManager getAllowlistManager(@NonNull Context context) {
        return context.getSystemService(AllowlistManager.class);
    }

    /**
     * Gets a list of valid targets for {@code agentSignedPackage}.
     *
     * <p>Lazily retrieve from the remote source if unavailable in local cache. In most cases, the
     * caller of AppFunction is very limited. Therefore, the cache miss for follow up query should
     * be less common. This can reduce the IPC latency for each request.
     */
    @NonNull
    @RequiresPermission(android.Manifest.permission.QUERY_ALLOWLIST)
    private CompletableFuture<ArraySet<String>> getValidTargetPackages(
            @NonNull Context context, @NonNull SignedPackage agentSignedPackage) {
        synchronized (mCacheLock) {
            ArraySet<String> cachedAllowlistTargets = mCache.get(agentSignedPackage);
            if (cachedAllowlistTargets != null) {
                return AndroidFuture.completedFuture(cachedAllowlistTargets);
            }
        }
        ArrayList<SignedPackage> agentSignedPackages = new ArrayList<>();
        agentSignedPackages.add(agentSignedPackage);
        AllowlistRequest request = buildAllowlistRequest(agentSignedPackages);
        return queryAllowlistFuture(context, request)
                .thenCompose(
                        (response) -> {
                            return processAllowlistResponse(agentSignedPackage, response);
                        })
                .thenApply(
                        (allowlistTargets) -> {
                            synchronized (mCacheLock) {
                                mCache.put(agentSignedPackage, allowlistTargets);
                            }
                            return allowlistTargets;
                        });
    }

    private CompletableFuture<ArraySet<String>> processAllowlistResponse(
            @NonNull SignedPackage agentSignedPackage, @NonNull AllowlistResponse response) {
        Objects.requireNonNull(agentSignedPackage);
        Objects.requireNonNull(response);

        if (response.getStatus() != AllowlistManager.RESPONSE_STATUS_SUCCESS) {
            return AndroidFuture.failedFuture(
                    new AllowlistResponseException(
                            "Unable to resolve allowlist from remote source.",
                            response.getStatus()));
        }

        SignedPackageMultiMap allowlistMultiMap =
                response.getData()
                        .getParcelable(
                                AllowlistManager.RESPONSE_KEY_ALLOWED_PACKAGE_MULTI_MAP,
                                SignedPackageMultiMap.class);
        ArraySet<String> allowlistTargets = new ArraySet<>();
        if (allowlistMultiMap != null) {
            List<SignedPackage> allowlistSignedPackages =
                    allowlistMultiMap.getMap().getOrDefault(agentSignedPackage, List.of());
            for (SignedPackage allowlistSignedPackage : allowlistSignedPackages) {
                allowlistTargets.add(allowlistSignedPackage.getPackageName());
            }
        }
        return AndroidFuture.completedFuture(allowlistTargets);
    }

    @RequiresPermission(android.Manifest.permission.QUERY_ALLOWLIST)
    private AndroidFuture<AllowlistResponse> queryAllowlistFuture(
            @NonNull Context context, @NonNull AllowlistRequest request) {
        AndroidFuture<AllowlistResponse> future = new AndroidFuture<>();
        getAllowlistManager(context)
                .queryAllowlist(
                        request,
                        mThreadExecutor,
                        new Consumer<>() {
                            @Override
                            public void accept(@NonNull AllowlistResponse response) {
                                future.complete(response);
                            }
                        });
        return future;
    }

    @Nullable
    @RequiresPermission(android.Manifest.permission.INTERACT_ACROSS_USERS)
    private PackageInfo getPackageInfo(@NonNull String packageName, Context userContext) {
        try {
            return userContext
                    .getPackageManager()
                    .getPackageInfo(
                            packageName,
                            PackageManager.PackageInfoFlags.of(
                                    PackageManager.GET_SIGNING_CERTIFICATES));
        } catch (PackageManager.NameNotFoundException e) {
            Slog.w(
                    TAG,
                    "Unable to resolve PackageInfo for "
                            + packageName
                            + " in user "
                            + userContext.getUser().getIdentifier());
            return null;
        }
    }

    private final class OnAllowlistChangedListener implements Consumer<AllowlistRequest> {
        private final Context mContext;

        OnAllowlistChangedListener(@NonNull Context context) {
            mContext = Objects.requireNonNull(context);
        }

        @Override
        public void accept(AllowlistRequest request) {
            Set<SignedPackage> cachedAgentPackages;
            synchronized (mCacheLock) {
                cachedAgentPackages = mCache.snapshot().keySet();
            }
            if (cachedAgentPackages.isEmpty()) {
                return;
            }
            AllowlistRequest updatedRequest =
                    buildAllowlistRequest(new ArrayList<>(cachedAgentPackages));
            if (DEBUG) {
                Slog.d(TAG, "OnAllowlistChangedListener: " + updatedRequest);
            }
            queryAllowlistFuture(mContext, updatedRequest)
                    .thenApply(
                            (response) -> {
                                if (DEBUG) {
                                    Slog.d(TAG, "OnAllowlistChangedListener response: " + response);
                                }
                                if (response.getStatus()
                                        != AllowlistManager.RESPONSE_STATUS_SUCCESS) {
                                    Slog.w(
                                            TAG,
                                            "OnAllowlistChangedListener#queryAllowlist failed with "
                                                    + "status: "
                                                    + response.getStatus());
                                    return false;
                                }
                                Bundle responseData = response.getData();
                                SignedPackageMultiMap allowlistMultiMap =
                                        responseData.getParcelable(
                                                AllowlistManager
                                                        .RESPONSE_KEY_ALLOWED_PACKAGE_MULTI_MAP,
                                                SignedPackageMultiMap.class);
                                if (allowlistMultiMap == null) return false;
                                Map<SignedPackage, List<SignedPackage>> allowlistMap =
                                        allowlistMultiMap.getMap();
                                if (DEBUG) {
                                    Slog.d(
                                            TAG,
                                            "OnAllowlistChangedListener allowlistMap: "
                                                    + allowlistMap);
                                }

                                ArraySet<SignedPackage> deletedAgents =
                                        new ArraySet<>(cachedAgentPackages);
                                deletedAgents.removeAll(allowlistMap.keySet());
                                synchronized (mCacheLock) {
                                    for (SignedPackage deletedAgent : deletedAgents) {
                                        mCache.remove(deletedAgent);
                                    }
                                }
                                for (SignedPackage signedPackage : allowlistMap.keySet()) {
                                    ArraySet<String> allowlistTargets = new ArraySet<>();
                                    List<SignedPackage> allowlistTargetSignedPackages =
                                            allowlistMap.getOrDefault(signedPackage, List.of());
                                    for (SignedPackage allowlistTargetSignedPackage :
                                            allowlistTargetSignedPackages) {
                                        allowlistTargets.add(
                                                allowlistTargetSignedPackage.getPackageName());
                                    }
                                    synchronized (mCacheLock) {
                                        mCache.put(signedPackage, allowlistTargets);
                                    }
                                }
                                return true;
                            })
                    .whenComplete(
                            (unused, exception) -> {
                                if (exception != null) {
                                    Slog.w(
                                            TAG,
                                            "OnAllowlistChangedListener failed with exception: "
                                                    + exception);
                                }
                            });
        }
    }

    @NonNull
    private AllowlistRequest buildAllowlistRequest(
            @NonNull ArrayList<SignedPackage> filterAgentPackages) {
        Bundle requestData = new Bundle();
        requestData.putParcelableArrayList(
                AllowlistManager.REQUEST_KEY_FILTER_PACKAGES, filterAgentPackages);
        // Empty filter targets means match all
        requestData.putParcelableArrayList(
                AllowlistManager.REQUEST_KEY_FILTER_TARGETS, new ArrayList<>());
        requestData.putBoolean(AllowlistManager.REQUEST_KEY_INSTALLED_PACKAGES_ONLY, true);
        return new AllowlistRequest(AllowlistManager.ALLOWLIST_ID_APP_FUNCTION, requestData);
    }

    @Nullable
    private byte[] getLatestCertificateDigest(@NonNull PackageInfo packageInfo) {
        SigningInfo signingInfo = packageInfo.signingInfo;
        if (signingInfo == null) {
            if (DEBUG) {
                Slog.d(TAG, "Unable to resolve SigningInfo from " + packageInfo.packageName);
            }
            return null;
        }
        // Multi-signer packages are not supported.
        Signature[] histories = signingInfo.getSigningCertificateHistory();
        if (histories == null || histories.length == 0) {
            if (DEBUG) {
                Slog.d(
                        TAG,
                        "Unable to resolve certificate history from " + packageInfo.packageName);
            }
            return null;
        }
        return histories[histories.length - 1].toByteArray();
    }

    private static final class AllowlistResponseException extends Exception {
        private final int mStatus;

        AllowlistResponseException(String message, int status) {
            super(message);
            mStatus = status;
        }

        int getStatus() {
            return mStatus;
        }

        @Override
        public String toString() {
            return super.toString() + " (status: " + mStatus + ")";
        }
    }

    @Override
    public void dump(@NonNull PrintWriter pw) {
        pw.println("AppSearchAppFunctionAllowlistReader:");

        synchronized (mCacheLock) {
            pw.println("  Cache:");
            Map<SignedPackage, ArraySet<String>> snapshot = mCache.snapshot();
            for (Map.Entry<SignedPackage, ArraySet<String>> entry : snapshot.entrySet()) {
                pw.println("    " + entry.getKey().toString() + ": " + entry.getValue());
            }
        }
    }

    /**
     * Computes the SHA256 digest of some data.
     *
     * @param data The data.
     * @return The digest or null if an error occurs.
     */
    public static @Nullable byte[] computeSha256DigestBytes(@NonNull byte[] data) {
        MessageDigest messageDigest;
        try {
            messageDigest = MessageDigest.getInstance("SHA256");
        } catch (NoSuchAlgorithmException e) {
            /* can't happen */
            return null;
        }

        messageDigest.update(data);

        return messageDigest.digest();
    }

    /** Gets the singleton instance. */
    public static AppSearchAppFunctionAllowlistReader getInstance(@NonNull Context context) {
        Executor executor =
                AppSearchEnvironmentFactory.getEnvironmentInstance().createSingleThreadExecutor();
        ServiceAppSearchConfig config =
                AppSearchComponentFactory.getConfigInstance(executor, context);
        if (sInstance == null) {
            sInstance =
                    new AppSearchAppFunctionAllowlistReader(
                            config.getAppFunctionAllowlistCacheSize(),
                            executor,
                            BackgroundThread.getExecutor());
        }
        return sInstance;
    }
}
