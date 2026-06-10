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

import static android.app.appsearch.AppSearchResult.RESULT_INTERNAL_ERROR;
import static android.app.appsearch.AppSearchResult.RESULT_UNAVAILABLE;

import android.aiseal.AiSealManager;
import android.annotation.NonNull;
import android.annotation.Nullable;
import android.annotation.WorkerThread;
import android.app.appsearch.exceptions.AppSearchException;
import android.app.appsearch.util.LogUtil;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.system.virtualmachine.VirtualMachine;
import android.system.virtualmachine.VirtualMachineException;
import android.system.virtualmachine.VirtualMachineManager;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.Log;

import com.android.appsearch.flags.Flags;
import com.android.internal.annotations.GuardedBy;
import com.android.internal.annotations.VisibleForTesting;
import com.android.isolated_storage_service.IIcingSearchEngine;
import com.android.server.appsearch.AppSearchComponentFactory;
import com.android.server.appsearch.InternalAppSearchLogger;
import com.android.server.appsearch.ServiceAppSearchConfig;
import com.android.server.appsearch.stats.VmInitializationStats;
import com.android.server.appsearch.stats.VmStartAttemptStats;
import com.android.server.appsearch.util.ExecutorManager;

import com.google.android.icing.proto.IcingSearchEngineOptions;
import com.google.android.icing.proto.InitializeResultProto;
import com.google.android.icing.proto.StatusProto;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/** Manages the isolated storage service and provides related services. */
public class IsolatedStorageServiceManager {
    static final String TAG = "IsolatedStorageServiceM";

    // TODO: b/389105038 - remove the temporary workaround for binder transaction limit.
    // Binder RPC max transaction allocation is 600 KiB.
    // - We use 512 KiB here. This will leave some room for non-page fields in the response protos
    // - The current max doc size is 512 KiB, but the result page retrieval logic will add at least
    //   one document into the page even if it exceeds this limit, so we're still able to get a
    //   single giant document in a single page.
    public static final int DEFAULT_MAX_PAGE_BYTES_LIMIT_FOR_ISOLATED_STORAGE = 512 * 1024;

    public static final String SYSTEM_PROPERTY_ENABLE_ISOLATED_STORAGE =
            "ro.appsearch.feature.enable_isolated_storage";
    public static final String SYSTEM_PROPERTY_ENABLE_NONPROTECTED_APPSEARCH_VM =
            "ro.enable.nonprotected_appsearch_vm";
    public static final String SYSTEM_PROPERTY_ENABLE_AISEAL = "ro.appsearch.feature.enable_aiseal";
    public static final String SYSTEM_PROPERTY_OVERRIDE_ISOLATED_STORAGE_MIGRATION_FREEZE =
            "ro.appsearch.feature.override_isolated_storage_migration_freeze";
    public static final String SYS_SHUTDOWN_REASON = "sys.shutdown.requested";
    public static final long DEFAULT_MEMORY_BYTES = 79 * 1024 * 1024;
    public static final boolean DEFAULT_ISOLATED_STORAGE_DISABLED = false;
    public static final boolean DEFAULT_ISOLATED_STORAGE_MIGRATION_DISABLED = false;
    public static final boolean DEFAULT_AISEAL_STORAGE_ENABLED = false;
    public static final boolean DEFAULT_ISOLATED_STORAGE_DELETE_CE_VMS = false;
    public static final boolean DEFAULT_ISOLATED_STORAGE_ENABLE_UNFREEZING_MIGRATION = true;
    public static final boolean DEFAULT_ISOLATED_STORAGE_ENABLE_REVERSE_MIGRATION = false;
    private static final String ISOLATED_STORAGE_SERVICE =
            "com.android.appsearch.ISOLATED_STORAGE_SERVICE";
    private static final String ISOLATED_STORAGE_SERVICE_CLASS_NAME =
            "com.android.server.appsearch.isolated_storage_service.IsolatedStorageService";
    static final String ISOLATED_STORAGE_AISEAL_SERVICE = "isolated_storage_service";
    private static final String SYSTEM_PROPERTY_HW_TIMEOUT_MULTIPLIER = "ro.hw_timeout_multiplier";
    private static final int BINDING_WAIT_TIMEOUT_SECONDS = 10;
    private static final int PAYLOAD_WAIT_TIMEOUT_SECONDS = 61;
    private static final int MAX_VM_START_RETRIES = 3;
    private static final int MAX_REINITIALIZATION_RETRIES = 9;
    private static final int AISEAL_RESTART_WAIT_SECONDS = 10;
    private static final int MAX_ICING_INITIALIZATION_RETRIES = 3;

    public static final int BACKEND_NONE = 0;
    public static final int BACKEND_AEGIS = 1;
    public static final int BACKEND_AISEAL = 2;

    public static final UserHandle ISOLATED_STORAGE_USER = UserHandle.SYSTEM;
    private static final String SYSTEM_PROPERTY_ENABLE_DEBUG_BUILD = "ro.debuggable";
    private static final boolean IS_DEBUG_BUILD =
            SystemProperties.getInt(SYSTEM_PROPERTY_ENABLE_DEBUG_BUILD, /* def= */ 0) == 1;

    final Context mContext;
    private final ServiceAppSearchConfig mAppSearchConfig;
    private final boolean mAiSealEnabled;
    private final VmBackend mAegisBackend;
    private final VmBackend mAiSealBackend;

    // The primary VM backend that handles active operations. In normal migration, this is AISeal.
    // In a reverse migration (rollback), this is Aegis.
    @GuardedBy("mLock")
    private VmBackend mActiveVm;

    // The secondary VM backend used strictly as the source for data migration.
    // In normal migration, this is Aegis. In a reverse migration (rollback), this is AISeal.
    // This is null when no migration is occurring.
    @GuardedBy("mLock")
    private @Nullable VmBackend mMigrationVm;

    @GuardedBy("mLock")
    private final Set<UserHandle> mUsersRunningDataMigration = new ArraySet<>();

    private final ExecutorService mExecutorService;
    private final VmStateSignaler mVmStateSignaler;
    private final IsolatedStorageServiceDeathRecipient mIsolatedStorageServiceDeathRecipient =
            new IsolatedStorageServiceDeathRecipient();
    private final ReentrantLock mLock = new ReentrantLock();

    final VmDataUnlocker mVmUnlocker = new VmDataUnlocker();

    // The isolated storage service implemented by the apk to manage VM and pass VM connections.
    volatile IIsolatedStorageService mIsolatedStorageService;
    private volatile boolean mIsReconnecting = false;

    @GuardedBy("mLock")
    private IsolatedStorageServiceConnection mIsolatedStorageServiceConnection;

    private volatile boolean mIsBindingToIsolatedStorageService = false;
    private CompletableFuture<Void> mBindIsolatedStorageServiceFuture = new CompletableFuture<>();

    // The isolated storage service could be hosted by AiSealManager instead of the isolated
    // storage service apk.
    // TODO(b/465465109): Move AiSealManager and IsolatedStorageService instances to corresponding
    // implementations of VmBackend interface.
    volatile AiSealManager mAiSealManager;

    @GuardedBy("mLock")
    private final Map<UserHandle, UserInstance> mUserInstancesLocked = new ArrayMap<>();

    InternalAppSearchLogger mLogger;

    public IsolatedStorageServiceManager(
            @NonNull Context context,
            @NonNull ServiceAppSearchConfig appSearchConfig,
            @NonNull ExecutorService executorService) {
        mContext = Objects.requireNonNull(context);
        mAppSearchConfig = Objects.requireNonNull(appSearchConfig);
        mExecutorService = Objects.requireNonNull(executorService);
        mVmStateSignaler = new VmStateSignaler(mExecutorService);
        mAegisBackend = new AegisBackend(this);
        mAiSealBackend = new AiSealBackend(this);
        mAiSealEnabled = isAiSealEnabled(appSearchConfig);
        if (mAiSealEnabled) {
            mActiveVm = mAiSealBackend;
        } else {
            mActiveVm = mAegisBackend;
        }
        mMigrationVm = null;

        // TODO(b/422197198): consider using logger from the user instance instead of creating a new
        //   one here. For now, only 1 user is allowed to use the vm, but we should plan for
        //   multiple users in the future.
        mLogger = AppSearchComponentFactory.createLoggerInstance(mContext, appSearchConfig);
    }

    /** Returns the status of the active VM. */
    public int getVmStatus() {
        if (mLock.tryLock()) {
            try {
                return mActiveVm.getVmStatus();
            } catch (Exception | OutOfMemoryError e) {
                Log.e(TAG, "Unable to get VM status", e);
            } finally {
                mLock.unlock();
            }
        } else {
            Log.d(TAG, "Unable to lock mLock in getVmStatus");
        }
        return -1;
    }

    /**
     * Sets the active and migration backend VM roles.
     *
     * @param activeBackendType The backend type to set as the active VM.
     * @param migrationBackendType The backend type to set as the migration VM.
     */
    public void setVmRoles(int activeBackendType, int migrationBackendType) {
        synchronized (mLock) {
            mActiveVm = getBackend(activeBackendType);
            mMigrationVm = getBackend(migrationBackendType);
        }
    }

    @Nullable
    private VmBackend getBackend(int backendType) {
        switch (backendType) {
            case BACKEND_AEGIS:
                return mAegisBackend;
            case BACKEND_AISEAL:
                return mAiSealBackend;
            case BACKEND_NONE:
            default:
                return null;
        }
    }

    /** Sets whether a data migration is actively running for the given user. */
    public void setDataMigrationRunningForUser(@NonNull UserHandle userHandle, boolean isRunning) {
        synchronized (mLock) {
            if (isRunning) {
                mUsersRunningDataMigration.add(userHandle);
            } else {
                mUsersRunningDataMigration.remove(userHandle);
            }
        }
    }

    public static boolean isIsolatedStorageAvailable(
            @NonNull Context context, @NonNull ServiceAppSearchConfig appSearchConfig) {
        Objects.requireNonNull(context);
        Objects.requireNonNull(appSearchConfig);
        if (appSearchConfig.getIsolatedStorageDisabled() || !isolatedStorageFlagsSet()) {
            return false;
        }
        if (isAiSealEnabled(appSearchConfig)) {
            return isAiSealAvailable(context);
        } else {
            return deviceSupportsVmsAndNewApis(context);
        }
    }

    /** Gets whether isolated storage flags are all set. */
    static boolean isolatedStorageFlagsSet() {
        return Flags.enableIsolatedStorage()
                && SystemProperties.getBoolean(
                        SYSTEM_PROPERTY_ENABLE_ISOLATED_STORAGE, /* def= */ false);
    }

    /** Gets whether or not there is an isolated storage migration freeze override */
    public static boolean overrideIsolatedStorageMigrationFreeze() {
        return SystemProperties.getBoolean(
                SYSTEM_PROPERTY_OVERRIDE_ISOLATED_STORAGE_MIGRATION_FREEZE, /* def= */ false);
    }

    /** Checks whether the device supports protect VMs, and new FD->IBinder VM APIs. */
    public static boolean deviceSupportsVmsAndNewApis(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
            Log.i(
                    TAG,
                    "API level too low to support isolated storage service: "
                            + Build.VERSION.SDK_INT);
            return false;
        }
        VirtualMachineManager vmm = context.getSystemService(VirtualMachineManager.class);
        // Devices that support AVF are not required to support protected VMs.
        if (vmm == null) {
            return false;
        }

        boolean nonProtectedAppSearchVmEnabled = isNonProtectedVmEnabled();
        int requiredCapability =
                nonProtectedAppSearchVmEnabled
                        ? VirtualMachineManager.CAPABILITY_NON_PROTECTED_VM
                        : VirtualMachineManager.CAPABILITY_PROTECTED_VM;
        return (vmm.getCapabilities() & requiredCapability) != 0;
    }

    public static boolean isNonProtectedVmEnabled() {
        return SystemProperties.getBoolean(
                SYSTEM_PROPERTY_ENABLE_NONPROTECTED_APPSEARCH_VM, /* def= */ false);
    }

    /** Checks if the AiSeal feature is enabled. */
    public boolean isAiSealEnabled() {
        return mAiSealEnabled;
    }

    private static boolean isAiSealEnabled(@NonNull ServiceAppSearchConfig appSearchConfig) {
        return Flags.enableAisealIsolatedStorage()
                && appSearchConfig.getAiSealStorageEnabled()
                && SystemProperties.getBoolean(SYSTEM_PROPERTY_ENABLE_AISEAL, /* def= */ false);
    }

    /** Determines if the AiSeal service is currently available and accessible on the device. */
    public static boolean isAiSealAvailable(@NonNull Context context) {
        Objects.requireNonNull(context);
        if (context.getSystemService(AiSealManager.class) == null) {
            Log.w(TAG, "AiSeal is enabled, but AiSealManager is not available");
            return false;
        }
        return true;
    }

    /** Cleans up the isolated storage service related data. */
    public static void cleanUp(@NonNull Context context, @NonNull Consumer<Void> onSuccess) {
        Objects.requireNonNull(context);
        Objects.requireNonNull(onSuccess);

        String packageName = maybeGetPackageName(context);
        if (packageName == null) {
            Log.e(TAG, "Unable to get isolated storage service package name");
            return;
        }
        Intent intent = new Intent();
        intent.setClassName(packageName, ISOLATED_STORAGE_SERVICE_CLASS_NAME);
        ExecutorService executorService = ExecutorManager.createDefaultExecutorService();
        ServiceConnection connection =
                new ServiceConnection() {
                    @Override
                    public void onServiceConnected(ComponentName name, IBinder service) {
                        executorService.execute(
                                () -> {
                                    try {
                                        // TODO(b/465465109): Check if we can call mActiveVm's
                                        // deleteVm here, it's a static method and can be called
                                        // when vm is not enabled hence this way.
                                        if (IIsolatedStorageService.Stub.asInterface(service)
                                                .deleteVm()) {
                                            Log.i(TAG, "Deleted the VM");
                                            onSuccess.accept(null);
                                        } else {
                                            Log.e(TAG, "VM not deleted");
                                        }
                                    } catch (Exception e) {
                                        Log.e(TAG, "Unable to delete VM", e);
                                    }
                                    context.unbindService(this);
                                });
                    }

                    @Override
                    public void onServiceDisconnected(ComponentName name) {}
                };
        try {
            context.bindServiceAsUser(
                    intent,
                    connection,
                    Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT,
                    ISOLATED_STORAGE_USER);
        } catch (Exception e) {
            Log.e(TAG, "Unable to bind to " + ISOLATED_STORAGE_SERVICE, e);
        }
    }

    /**
     * Initializes the isolated storage service if not already.
     *
     * <p>This will bind to the isolated storage service, start the VM, and connects to the VM if
     * not already.
     */
    public void initialize() throws AppSearchException {
        initialize(
                /* forceVmRestart= */ false,
                MAX_VM_START_RETRIES,
                /* numRetriesForVmConnect= */ 1,
                VmInitializationStats.VM_INIT_TYPE_BOOTING);
    }

    /**
     * Initializes the isolated storage service if not already.
     *
     * <p>This will bind to the isolated storage service, start the VM, and connects to the VM if
     * not already.
     *
     * @param forceVmRestart Whether to force restarting the VM.
     * @param numRetriesForVmStart Number of retries when starting the VM.
     * @param numRetriesForVmConnect Number of retries when connecting to the VM.
     * @param vmInitType {@link VmInitializationStats.VmInitType} enum.
     */
    private void initialize(
            boolean forceVmRestart,
            int numRetriesForVmStart,
            int numRetriesForVmConnect,
            @VmInitializationStats.VmInitType int vmInitType)
            throws AppSearchException {
        synchronized (mLock) {
            if (mMigrationVm != null) {
                try {
                    mMigrationVm.initialize(
                            forceVmRestart,
                            numRetriesForVmStart,
                            numRetriesForVmConnect,
                            vmInitType);
                } catch (Exception e) {
                    Log.e(TAG, "Failed to initialize migration VM", e);
                }
            }
            if (mActiveVm != null) {
                mActiveVm.initialize(
                        forceVmRestart, numRetriesForVmStart, numRetriesForVmConnect, vmInitType);
            } else {
                throw new AppSearchException(
                        RESULT_INTERNAL_ERROR, "Active VM backend is null during initialization");
            }
        }
    }

    /** Called when the user unlocks the device. */
    public void onUserUnlocking(
            @NonNull ServiceAppSearchConfig appSearchConfig, @NonNull UserHandle userHandle) {
        Objects.requireNonNull(appSearchConfig);
        Objects.requireNonNull(userHandle);

        if (!isUserAllowed(userHandle)) {
            // Currently the Isolated Storage Service only stores data for the primary
            // user. Ignore calls for other users. In the future, when the Isolated Storage
            // service supports multiple users, we may handle this call appropriately.
            Log.i(TAG, "ignoring onUserUnlocking call for disallowed user " + userHandle);
            return;
        }

        Log.i(TAG, "onUserUnlocking");
        mVmStateSignaler.scheduleEnablement();
        mVmUnlocker.onUserUnlocking(userHandle);

        synchronized (mLock) {
            if (appSearchConfig.getIsolatedStorageDeleteCeVms()) {
                try {
                    mActiveVm.cleanUpOldVms();
                } catch (RemoteException e) {
                    Log.e(TAG, "Unable to clean up old VMs", e);
                }
            }
        }
    }

    /** Removes the icing instance for the corresponding userHandle */
    public void removeUserInstance(UserHandle userHandle) {
        synchronized (mLock) {
            UserInstance userInstanceToRemove = mUserInstancesLocked.get(userHandle);
            if (userInstanceToRemove != null) {
                // If migration is running, we ONLY clean up the migration connection
                if (mUsersRunningDataMigration.contains(userHandle)
                        && userInstanceToRemove.getMigrationEngine() != null) {
                    try {
                        if (mMigrationVm != null) {
                            mMigrationVm.removeIcingConnection(userHandle);
                        }
                    } catch (RemoteException e) {
                        Log.e(
                                TAG,
                                "Unable to remove Isolated Icing connection for user: "
                                        + userHandle,
                                e);
                    }
                    userInstanceToRemove.clearMigrationEngine();
                    return; // Preserve the active engine's UserInstance
                }
            }

            // Normal shutdown fallback.
            mUserInstancesLocked.remove(userHandle);
            if (userInstanceToRemove != null) {
                try {
                    if (userInstanceToRemove.getActiveEngine() != null) {
                        mActiveVm.removeIcingConnection(userHandle);
                    }
                    if (mMigrationVm != null && userInstanceToRemove.getMigrationEngine() != null) {
                        mMigrationVm.removeIcingConnection(userHandle);
                    }
                } catch (RemoteException e) {
                    Log.e(
                            TAG,
                            "Unable to remove Isolated Icing connection for user: " + userHandle,
                            e);
                }
            }
        }
    }

    /** Binds to the isolated storage service if not already. */
    @WorkerThread
    @GuardedBy("mLock")
    void bindIsolatedStorageServiceLocked() throws AppSearchException {
        if (mIsolatedStorageService != null) {
            Log.i(TAG, "Isolated storage service already bound");
            return;
        }
        Log.i(TAG, "Binding to " + ISOLATED_STORAGE_SERVICE);

        String packageName = maybeGetPackageName(mContext);
        if (packageName == null) {
            throw new AppSearchException(
                    RESULT_INTERNAL_ERROR, "Unable to get isolated storage service package name");
        }

        Log.i(
                TAG,
                "Isolated Storage Service binding status: " + mIsBindingToIsolatedStorageService);
        if (!Flags.enableIsolatedStorageConnectionFix() || !mIsBindingToIsolatedStorageService) {
            Intent intent = new Intent();
            intent.setClassName(packageName, ISOLATED_STORAGE_SERVICE_CLASS_NAME);
            mBindIsolatedStorageServiceFuture = new CompletableFuture<>();

            if (mIsolatedStorageServiceConnection != null) {
                Log.i(
                        TAG,
                        "Unbinding old Isolated Storage Service connection before creating a"
                                + " new one");
                cleanUpIsolatedStorageServiceConnection(mIsolatedStorageServiceConnection);
            }

            mIsolatedStorageServiceConnection =
                    new IsolatedStorageServiceConnection(mBindIsolatedStorageServiceFuture);
            mIsBindingToIsolatedStorageService =
                    mContext.bindServiceAsUser(
                            intent,
                            mIsolatedStorageServiceConnection,
                            Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT,
                            ISOLATED_STORAGE_USER);
        }

        try {
            mBindIsolatedStorageServiceFuture.get(BINDING_WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            String msg =
                    "Timed out waiting to bind to "
                            + ISOLATED_STORAGE_SERVICE
                            + ". Service binding in progress: "
                            + mIsBindingToIsolatedStorageService;
            Log.e(TAG, msg, e);
            // If mIsolatedStorageService is null and we are not actively binding to the service,
            // there
            // may have been a binding error. Clean-up the binder connection to avoid exhausting the
            // service
            // limit.
            if (mIsolatedStorageService == null && !mIsBindingToIsolatedStorageService) {
                cleanUpIsolatedStorageServiceConnection(mIsolatedStorageServiceConnection);
            }
            throw new AppSearchException(RESULT_UNAVAILABLE, msg, e);
        }
        if (mIsolatedStorageService == null) {
            // If mIsolatedStorageService is null and we are not actively binding to the service,
            // there
            // may have been a binding error. Clean-up the binder connection to avoid exhausting the
            // service
            // limit.
            String msg;
            if (!mIsBindingToIsolatedStorageService) {
                msg = "Failed to bind to " + ISOLATED_STORAGE_SERVICE;
                Log.e(TAG, msg);
                cleanUpIsolatedStorageServiceConnection(mIsolatedStorageServiceConnection);
            } else {
                msg = "Binding to " + ISOLATED_STORAGE_SERVICE + " still in progress";
                Log.i(TAG, msg);
            }
            throw new AppSearchException(RESULT_UNAVAILABLE, msg);
        }
    }

    /** Connects to the VM isolated storage service if not already. */
    @WorkerThread
    @GuardedBy("mLock")
    void connectToVmIsolatedStorageServiceLocked(
            boolean forceVmRestart,
            int numRetriesForVmStart,
            int numRetriesForVmConnect,
            @Nullable VmInitializationStats.Builder statsBuilder)
            throws AppSearchException {
        Log.i(TAG, "Connecting to vm");
        // Wait for VM payload to be ready if using isolated storage service instead of AiSeal.
        if (mIsolatedStorageService != null) {
            waitForVmPayloadReadyLocked(forceVmRestart, numRetriesForVmStart, statsBuilder);
        } else if (mAiSealManager != null && isReconnecting()) {
            // When we reconnect to the AiSeal VM after payload is dead, we need to wait for it to
            // restart before trying to connect to the payload, because AiSeal will throw an
            // exception when we try to connect to the payload during VM shutdown.
            // TODO(b/496652946): Wait on AiSeal to notify us when is payload ready to connect
            Log.i(TAG, "Waiting for AiSeal VM to restart");
            try {
                Thread.sleep(AISEAL_RESTART_WAIT_SECONDS * 1000);
            } catch (InterruptedException e) {
                Log.e(TAG, "failed to sleep", e);
            }
        }
        connectToVmBinderWithRetryLocked(numRetriesForVmConnect);
        Log.i(TAG, "Successfully connected to vm");
    }

    @GuardedBy("mLock")
    private void connectToVmBinderWithRetryLocked(int numRetries) throws AppSearchException {
        boolean success = connectToVmBinderLocked();
        while (!success && --numRetries > 0) {
            Log.i(TAG, "Unable to connect to vm binder, retrying");
            success = connectToVmBinderLocked();
        }
        if (!success) {
            throw new AppSearchException(
                    RESULT_UNAVAILABLE,
                    "Unable to connect to vm binder after " + numRetries + " retries");
        }
    }

    @GuardedBy("mLock")
    private boolean connectToVmBinderLocked() {
        try {
            boolean success = false;
            if (mMigrationVm != null) {
                success |= mMigrationVm.connectService();
            }
            success |= mActiveVm.connectService();
            return success;
        } catch (Exception e) {
            Log.e(TAG, "Unable to connect to vm", e);
            return false;
        }
    }

    @GuardedBy("mLock")
    IBinder connectToIsolatedStorageServiceVmBinderLocked() throws VirtualMachineException {
        return VirtualMachine.binderFromPreconnectedClient(
                () -> {
                    try {
                        ParcelFileDescriptor pfd = getVmConnectionLocked();
                        if (pfd == null) {
                            throw new NullPointerException("Null PFD VM connection");
                        }
                        return pfd;
                    } catch (Exception e) {
                        Log.e(TAG, "Unable to get vm connection", e);
                        throw new RuntimeException(e);
                    }
                });
    }

    @GuardedBy("mLock")
    private void cleanUpIsolatedStorageServiceConnection(
            IsolatedStorageServiceConnection connectionToUnbind) {
        if (Flags.enableIsolatedStorageConnectionFix()) {
            if (mIsolatedStorageServiceConnection == connectionToUnbind
                    && mIsolatedStorageServiceConnection != null) {
                // Unbind to avoid exhausting the service connection limit
                try {
                    mContext.unbindService(mIsolatedStorageServiceConnection);
                    Log.i(TAG, "Unbind IsolatedStorageService Connection");
                } catch (Exception e) {
                    Log.e(
                            TAG,
                            "Unbind IsolatedStorageService Connection failed: " + e.getMessage());
                }
                // Reset the current service connection
                mIsolatedStorageServiceConnection = null;
            } else {
                // A mismatched connection is not necessarily an error. For example, when the
                // service dies or is killed, both onBindingDied and onServiceDisconnected are
                // called. In order to ensure that the service connection is appropriately unbound
                // under all circumstances, we must call cleanUpIsolatedStorageServiceConnection()
                // in both onBindingDied and onServiceDisconnected. Comparing the service connection
                // here is to ensure that we don't accidentally cleanup a new service connection
                // that is currently being created.
                Log.i(
                        TAG,
                        "Isolated Storage Service connection does not match or connection is null: "
                                + (mIsolatedStorageServiceConnection == null));
            }
        } else {
            Log.i(TAG, "Isolated Storage connection fix not enabled...Skipping connection unbind");
        }
    }

    /**
     * Gets the package name via service action name.
     *
     * <p>Return {@code null} if service not found.
     */
    private static @Nullable String maybeGetPackageName(@NonNull Context context) {
        Objects.requireNonNull(context);

        PackageManager pm = context.getPackageManager();
        Intent serviceIntent = new Intent(ISOLATED_STORAGE_SERVICE);
        List<ResolveInfo> resolveInfos =
                pm.queryIntentServices(
                        serviceIntent,
                        // Matches services from system applications that are direct boot aware
                        // or unaware.
                        PackageManager.GET_SERVICES
                                | PackageManager.MATCH_SYSTEM_ONLY
                                | PackageManager.MATCH_DIRECT_BOOT_AWARE
                                | PackageManager.MATCH_DIRECT_BOOT_UNAWARE);
        if (resolveInfos.isEmpty()) {
            Log.e(TAG, "Service " + ISOLATED_STORAGE_SERVICE + " not found");
            return null;
        }
        return resolveInfos.get(0).serviceInfo.packageName;
    }

    @GuardedBy("mLock")
    private void waitForVmPayloadReadyLocked(
            boolean forceVmRestart,
            int numRetries,
            @Nullable VmInitializationStats.Builder statsBuilder)
            throws AppSearchException {
        boolean vmStarted = false;
        ServiceConfig serviceConfig = createServiceConfig();

        try {
            for (int i = 0; i < numRetries; i++) {
                boolean nonProtectedAppSearchVmEnabled = isNonProtectedVmEnabled();
                if (isValidShutdown()) {
                    Log.i(
                            TAG,
                            "System initiated valid shutdown request. Abort attempting to"
                                    + " reconnect.");
                    return;
                }
                int timeoutMultiplier =
                        SystemProperties.getInt(
                                SYSTEM_PROPERTY_HW_TIMEOUT_MULTIPLIER, /* def= */ 1);
                // Square the timeout multiplier to ensure ample time for VMs in emulators, which
                // are known to run slower, and even slower for nested virtualization.
                int timeout = PAYLOAD_WAIT_TIMEOUT_SECONDS * timeoutMultiplier * timeoutMultiplier;
                VmStartResult result =
                        mIsolatedStorageService.startVm(serviceConfig, timeout, forceVmRestart);
                if (statsBuilder != null) {
                    statsBuilder.addStartAttemptStats(
                            new VmStartAttemptStats.Builder()
                                    .setStatusCode(result.pStatusCode)
                                    .setLatencyMillis(result.pTotalLatencyMillis)
                                    .build());
                }

                if (result.pStatusCode == VmStartAttemptStats.VM_START_STATUS_SUCCESS) {
                    vmStarted = true;
                    break;
                }
                Log.w(TAG, "Unable to wait for payload ready, retrying");
                forceVmRestart = false;
            }
        } catch (Exception e) {
            Log.e(TAG, "Unable to wait for pVM to be ready", e);
            if (statsBuilder != null) {
                statsBuilder.addStartAttemptStats(
                        new VmStartAttemptStats.Builder()
                                .setStatusCode(VmStartAttemptStats.VM_START_STATUS_ERROR)
                                .build());
            }
            throw new AppSearchException(RESULT_UNAVAILABLE, "Failed to start VM and load payload");
        }
        if (!vmStarted) {
            throw new AppSearchException(
                    RESULT_UNAVAILABLE, "Unable to wait for payload ready after retries");
        }
    }

    @NonNull
    @GuardedBy("mLock")
    private ParcelFileDescriptor getVmConnectionLocked()
            throws RemoteException, NullPointerException, IllegalStateException {
        ParcelFileDescriptor pfd = mIsolatedStorageService.getVmConnection();
        if (pfd == null) {
            throw new NullPointerException("Null PFD VM connection");
        } else if (pfd.getFd() < 0) {
            throw new IllegalStateException("PFD VM connection is an invalid FD: " + pfd.getFd());
        }
        return pfd;
    }

    /**
     * Return true iff data from this user can be stored in isolatedStorage.
     *
     * <p>To ensure that data is encrypted with the appropriate credential encryption (CE) keys, we
     * restrict Isolated Storage usage to only users running with the same ID as the Isolated
     * Storage Service user. Other users should store their data in conventionally protected
     * storage, which has equivalent security properties.
     */
    public static boolean isUserAllowed(@NonNull UserHandle id) {
        return ISOLATED_STORAGE_USER.equals(id);
    }

    private ServiceConfig createServiceConfig() {
        ServiceConfig config = new ServiceConfig();
        config.pVmMemoryBytes = mAppSearchConfig.getIsolatedStorageMemoryBytes();
        config.pCachedSamplingInterval = mAppSearchConfig.getCachedSamplingIntervalDefault();
        config.pCachedMinTimeIntervalBetweenSamplesMillis =
                mAppSearchConfig.getCachedMinTimeIntervalBetweenSamplesMillis();
        return config;
    }

    /** Signals that a VM activity starts. */
    void signalActivityStarts() {
        mVmStateSignaler.signalActivityStarts();
    }

    /** Signals that a VM activity ends. */
    void signalActivityEnds() {
        mVmStateSignaler.signalActivityEnds();
    }

    void setIcingSearchEngineOptions(
            @NonNull UserHandle userHandle, @NonNull IcingSearchEngineOptions options) {
        Objects.requireNonNull(userHandle);
        Objects.requireNonNull(options);
        synchronized (mLock) {
            if (!mUserInstancesLocked.containsKey(userHandle)) {
                // Prevent the second engine's initialization from overwriting the UserInstance.
                mUserInstancesLocked.put(userHandle, new UserInstance(options));
            }
        }
    }

    boolean isReconnecting() {
        return mIsReconnecting;
    }

    @NonNull
    Future<com.android.isolated_storage_service.IIsolatedStorageService>
            getVmIsolatedStorageServiceAsync() {
        CompletableFuture<com.android.isolated_storage_service.IIsolatedStorageService> future =
                new CompletableFuture<>();
        mExecutorService.execute(
                () -> {
                    synchronized (mLock) {
                        try {
                            // initialize the isolated storage service if not already
                            initialize();
                        } catch (AppSearchException e) {
                            future.completeExceptionally(e);
                            return;
                        }
                        com.android.isolated_storage_service.IIsolatedStorageService
                                activeVmService =
                                        mActiveVm == null
                                                ? null
                                                : mActiveVm.getVmIsolatedStorageService();
                        com.android.isolated_storage_service.IIsolatedStorageService
                                migrationVmService =
                                        mMigrationVm == null
                                                ? null
                                                : mMigrationVm.getVmIsolatedStorageService();
                        if (activeVmService == null && migrationVmService == null) {
                            future.completeExceptionally(
                                    new AppSearchException(
                                            RESULT_UNAVAILABLE,
                                            "No VM isolated storage service found"));
                            return;
                        }
                        future.complete(
                                activeVmService != null ? activeVmService : migrationVmService);
                    }
                });
        return future;
    }

    @Nullable
    IIcingSearchEngine getVmIcingInstanceOrNull(@NonNull UserHandle userHandle) {
        synchronized (mLock) {
            UserInstance userInstance = mUserInstancesLocked.get(userHandle);
            if (userInstance == null) {
                return null;
            }

            // Cleanly prioritize the migration engine during migration teardown
            if (mUsersRunningDataMigration.contains(userHandle)
                    && userInstance.getMigrationEngine() != null) {
                return userInstance.getMigrationEngine();
            }

            IIcingSearchEngine activeEngine = userInstance.getActiveEngine();
            if (activeEngine != null) {
                return activeEngine;
            }
            return userInstance.getMigrationEngine();
        }
    }

    /** Create Active VM instance */
    @NonNull
    public Future<IIcingSearchEngine> getOrCreateActiveVmIcingInstanceAsync(
            @NonNull UserHandle userHandle) {
        return getOrCreateSpecificVmIcingInstanceAsync(userHandle, /* isActiveVm= */ true);
    }

    /** Create Migration VM instance */
    @NonNull
    public Future<IIcingSearchEngine> getOrCreateMigrationVmIcingInstanceAsync(
            @NonNull UserHandle userHandle) {
        return getOrCreateSpecificVmIcingInstanceAsync(userHandle, /* isActiveVm= */ false);
    }

    @NonNull
    private Future<IIcingSearchEngine> getOrCreateSpecificVmIcingInstanceAsync(
            @NonNull UserHandle userHandle, boolean isActiveVm) {
        CompletableFuture<IIcingSearchEngine> future = new CompletableFuture<>();
        mExecutorService.execute(
                () -> {
                    synchronized (mLock) {
                        try {
                            initialize();
                            UserInstance userInstance = mUserInstancesLocked.get(userHandle);
                            if (userInstance == null) {
                                // This should not happen if setIcingSearchEngineOptions was called.
                                future.completeExceptionally(
                                        new IllegalStateException("UserInstance not found"));
                                return;
                            }
                            IIcingSearchEngine cachedEngine =
                                    isActiveVm
                                            ? userInstance.getActiveEngine()
                                            : userInstance.getMigrationEngine();
                            if (cachedEngine != null) {
                                userInstance.reinitializeIfNeeded();
                                future.complete(cachedEngine);
                                return;
                            }

                            VmBackend targetVm = isActiveVm ? mActiveVm : mMigrationVm;
                            String vmName = isActiveVm ? "Active VM" : "Migration VM";
                            if (targetVm == null) {
                                future.completeExceptionally(
                                        new IllegalStateException(vmName + " is not available."));
                                return;
                            }
                            IIcingSearchEngine engine =
                                    targetVm.getOrCreateIcingConnection(userHandle);
                            if (isActiveVm) {
                                userInstance.setActiveEngine(engine);
                            } else {
                                userInstance.setMigrationEngine(engine);
                            }
                            userInstance.reinitializeIfNeeded();
                            future.complete(engine);
                        } catch (Exception e) {
                            future.completeExceptionally(e);
                        }
                    }
                });
        return future;
    }

    private final class UserInstance {
        private final Object mLock = new Object();
        private final IcingSearchEngineOptions mOptions;

        @GuardedBy("mLock")
        private IIcingSearchEngine mActiveEngineLocked;

        @GuardedBy("mLock")
        private IIcingSearchEngine mMigrationEngineLocked;

        @GuardedBy("mLock")
        private boolean mRequiresReInitializationLocked = false;

        UserInstance(IcingSearchEngineOptions options) {
            mOptions = options;
        }

        @Nullable
        IIcingSearchEngine getActiveEngine() {
            synchronized (mLock) {
                return mActiveEngineLocked;
            }
        }

        @Nullable
        IIcingSearchEngine getMigrationEngine() {
            synchronized (mLock) {
                return mMigrationEngineLocked;
            }
        }

        void setActiveEngine(@NonNull IIcingSearchEngine engine) {
            synchronized (mLock) {
                mActiveEngineLocked = Objects.requireNonNull(engine);
            }
        }

        void setMigrationEngine(@NonNull IIcingSearchEngine engine) {
            synchronized (mLock) {
                mMigrationEngineLocked = Objects.requireNonNull(engine);
            }
        }

        void clearMigrationEngine() {
            synchronized (mLock) {
                mMigrationEngineLocked = null;
            }
        }

        void reset() {
            synchronized (mLock) {
                mActiveEngineLocked = null;
                mMigrationEngineLocked = null;
                mRequiresReInitializationLocked = true;
            }
        }

        void reinitializeIfNeeded() {
            synchronized (mLock) {
                if (!mRequiresReInitializationLocked) {
                    return;
                }
                if (mActiveEngineLocked == null && mMigrationEngineLocked == null) {
                    Log.e(TAG, "reinitializeIfNeeded: both engines are null");
                    return;
                }
                Log.i(TAG, "reinitializing icing instance...");
                mRequiresReInitializationLocked = !initializeIcingWithRetryLocked();
            }
        }

        @GuardedBy("mLock")
        private boolean initializeIcingWithRetryLocked(
                IIcingSearchEngine engine, String engineName) {
            boolean succeeded = false;
            for (int i = 0; i < MAX_ICING_INITIALIZATION_RETRIES; i++) {
                if (initializeIcingLocked(engine)) {
                    succeeded = true;
                    break;
                }
            }
            if (succeeded) {
                Log.i(TAG, "successfully initialized icing instance for " + engineName);
            } else {
                Log.e(
                        TAG,
                        "failed to initialize icing after "
                                + MAX_ICING_INITIALIZATION_RETRIES
                                + " retries for "
                                + engineName);
            }
            return succeeded;
        }

        @GuardedBy("mLock")
        private boolean initializeIcingWithRetryLocked() {
            boolean succeeded = true;
            if (mActiveEngineLocked != null) {
                succeeded &= initializeIcingWithRetryLocked(mActiveEngineLocked, "Active");
            }
            if (mMigrationEngineLocked != null) {
                succeeded &= initializeIcingWithRetryLocked(mMigrationEngineLocked, "Migration");
            }
            return succeeded;
        }

        @GuardedBy("mLock")
        private boolean initializeIcingLocked(IIcingSearchEngine engine) {
            boolean succeeded = false;
            try {
                signalActivityStarts();
                byte[] resultBytes = engine.initialize(mOptions.toByteArray());
                InitializeResultProto result = InitializeResultProto.parseFrom(resultBytes);
                if (result.getStatus().getCode() == StatusProto.Code.OK) {
                    succeeded = true;
                } else {
                    Log.e(
                            TAG,
                            "failed to initialize icing: "
                                    + result.getStatus().getCode().getNumber()
                                    + " "
                                    + result.getStatus().getMessage());
                }
            } catch (Exception e) {
                Log.e(TAG, "failed to initialize icing", e);
            } finally {
                signalActivityEnds();
            }
            return succeeded;
        }
    }

    /** A connection to the isolated storage service. */
    private final class IsolatedStorageServiceConnection implements ServiceConnection {
        private final CompletableFuture<Void> mFuture;

        IsolatedStorageServiceConnection(@NonNull CompletableFuture<Void> future) {
            mFuture = Objects.requireNonNull(future);
        }

        @Override
        public void onServiceConnected(ComponentName className, IBinder service) {
            mExecutorService.execute(
                    () -> {
                        Log.i(TAG, "Establishing mIsolatedStorageService interface");
                        mIsolatedStorageService = IIsolatedStorageService.Stub.asInterface(service);
                        mIsBindingToIsolatedStorageService = false;
                        IBinder binder = mIsolatedStorageService.asBinder();
                        try {
                            binder.linkToDeath(
                                    mIsolatedStorageServiceDeathRecipient, /* flags= */ 0);
                        } catch (RemoteException e) {
                            Log.e(
                                    TAG,
                                    "failed to register a recipient of died IsolatedStorageService"
                                            + " binder",
                                    e);
                        }
                        Log.i(TAG, "IsolatedStorageService connected");
                        mFuture.complete(null);
                    });
        }

        @Override
        public void onServiceDisconnected(ComponentName className) {
            Log.i(TAG, "IsolatedStorageService disconnected");
            mExecutorService.execute(
                    () -> {
                        synchronized (mLock) {
                            mIsolatedStorageService = null;
                            cleanUpIsolatedStorageServiceConnection(this);
                        }
                        mFuture.cancel(/* mayInterruptIfRunning= */ true);
                    });
        }

        @Override
        public void onBindingDied(ComponentName className) {
            // TODO(b/416509934): properly handle this when it's correctly triggered
            Log.i(TAG, "IsolatedStorageService binding died");
            mExecutorService.execute(
                    () -> {
                        synchronized (mLock) {
                            mIsolatedStorageService = null;
                            cleanUpIsolatedStorageServiceConnection(this);
                        }
                        mFuture.cancel(/* mayInterruptIfRunning= */ true);
                    });
        }

        @Override
        public void onNullBinding(ComponentName className) {
            Log.i(TAG, "IsolatedStorageService null binding");
            mFuture.cancel(/* mayInterruptIfRunning= */ true);
        }
    }

    private final class IsolatedStorageServiceDeathRecipient implements IBinder.DeathRecipient {
        @Override
        public void binderDied() {
            Log.w(TAG, "binderDied: IsolatedStorageService");
            if (isValidShutdown()) {
                Log.i(TAG, "VM initiated valid shutdown request. Not attempting to reconnect");
                return;
            }
            mExecutorService.execute(
                    () -> {
                        synchronized (mLock) {
                            mIsolatedStorageService = null;
                            cleanUpIsolatedStorageServiceConnection(
                                    mIsolatedStorageServiceConnection);
                        }
                        replaceVmIcingInstances();
                    });
        }
    }

    final void onVmIsolatedStorageServiceDied() {
        Log.w(TAG, "onVmIsolatedStorageServiceDied");
        if (isValidShutdown()) {
            Log.i(TAG, "VM initiated valid shutdown request. Not attempting to reconnect");
            return;
        }
        synchronized (mLock) {
            boolean isActiveVmDead =
                    mActiveVm != null && mActiveVm.getVmIsolatedStorageService() == null;
            boolean isMigrationVmDead =
                    mMigrationVm != null && mMigrationVm.getVmIsolatedStorageService() == null;
            if (!isActiveVmDead && !isMigrationVmDead) {
                Log.i(
                        TAG,
                        "Dead VM is neither active nor migration VM. Not attempting to"
                                + " reconnect");
                return;
            }
        }
        mExecutorService.execute(
                () -> {
                    synchronized (mLock) {
                        mVmUnlocker.onVmUnavailable();
                        for (UserInstance userInstance : mUserInstancesLocked.values()) {
                            userInstance.reset();
                        }
                    }
                    replaceVmIcingInstances();
                });
    }

    private boolean isValidShutdown() {
        String shutdownReason = SystemProperties.get(SYS_SHUTDOWN_REASON);
        if (shutdownReason != null && !shutdownReason.isEmpty()) {
            Log.i(TAG, "SHUTDOWN REQUESTED REASON: " + shutdownReason);
            return true;
        }
        return false;
    }

    private void replaceVmIcingInstances() {
        synchronized (mLock) {
            if (mActiveVm == null) {
                Log.i(TAG, "Active VM is null. Skipping replaceVmIcingInstances.");
                return;
            }
            try {
                mIsReconnecting = true;
                // TODO(b/421272017): add logs that will cover how many retries we're attempting
                // and whether they actually recover eventually.
                if (!reinitializeWithRetryLocked()) {
                    LogUtil.criticalError(
                            TAG,
                            "failed to re-initialize after "
                                    + MAX_REINITIALIZATION_RETRIES
                                    + " retries",
                            /* tr= */ null);
                    return;
                }

                for (UserHandle userHandle : mUserInstancesLocked.keySet()) {
                    try {
                        UserInstance userInstance = mUserInstancesLocked.get(userHandle);
                        if (userInstance.getActiveEngine() != null && mActiveVm != null) {
                            IIcingSearchEngine newActiveEngine =
                                    mActiveVm.getOrCreateIcingConnection(userHandle);
                            userInstance.setActiveEngine(newActiveEngine);
                        }
                        if (mMigrationVm != null && userInstance.getMigrationEngine() != null) {
                            IIcingSearchEngine newMigrationEngine =
                                    mMigrationVm.getOrCreateIcingConnection(userHandle);
                            userInstance.setMigrationEngine(newMigrationEngine);
                        }
                        userInstance.reinitializeIfNeeded();
                    } catch (RemoteException | AppSearchException e) {
                        Log.e(TAG, "failed to get vm icing instance for user " + userHandle, e);
                    }
                }
            } finally {
                mIsReconnecting = false;
            }
        }
    }

    @GuardedBy("mLock")
    private boolean reinitializeWithRetryLocked() {
        for (int i = 0; i < MAX_REINITIALIZATION_RETRIES; i++) {
            try {
                reinitializeLocked();
                return true;
            } catch (AppSearchException e) {
                Log.e(TAG, "failed to re-initialize after " + i + " retries");
            }
        }
        return false;
    }

    @GuardedBy("mLock")
    private void reinitializeLocked() throws AppSearchException {
        // try reconnecting without forcing restarting the VM first
        try {
            initialize(
                    /* forceVmRestart= */ false,
                    /* numRetriesForVmStart= */ 1,
                    /* numRetriesForVmConnect= */ 3,
                    VmInitializationStats.VM_INIT_TYPE_RECONNECTING);
            Log.i(TAG, "succeeded to re-initialize without forcing vm restart");
            return;
        } catch (Exception e) {
            LogUtil.criticalError(
                    TAG, "failed to re-initialize after without forcing vm restart", e);
        }
        initialize(
                /* forceVmRestart= */ true,
                /* numRetriesForVmStart= */ 1,
                /* numRetriesForVmConnect= */ 1,
                VmInitializationStats.VM_INIT_TYPE_RECONNECTING);
    }

    final class VmDataUnlocker {

        /**
         * The threshold to delete vm after encountering consecutive {@link DeadObjectException}
         * errors when trying to notify vm data unlock.
         */
        private static final int CONSECUTIVE_VM_DATA_UNLOCK_DOE_ERROR_THRESHOLD = 4;

        @GuardedBy("mLock")
        private boolean mIsUserUnlocked = false;

        @GuardedBy("mLock")
        private UserHandle mUnlockedUserHandle = null;

        @GuardedBy("mLock")
        private boolean mIsVmAvailable = false;

        @GuardedBy("mLock")
        private int mConsecutiveVmDataUnlockDoeErrorsLocked = 0;

        void onVmAvailable() throws RemoteException {
            synchronized (mLock) {
                mIsVmAvailable = true;
                tryVmDataUnlock();
            }
        }

        private void onVmUnavailable() {
            synchronized (mLock) {
                mIsVmAvailable = false;
            }
        }

        void onUserUnlocking(UserHandle userHandle) {
            synchronized (mLock) {
                mIsUserUnlocked = true;
                mUnlockedUserHandle = userHandle;
                try {
                    tryVmDataUnlock();
                } catch (Exception e) {
                    Log.e(TAG, "tryVmDataUnlock failed", e);
                }
            }
        }

        @GuardedBy("mLock")
        private void tryVmDataUnlock() throws RemoteException {
            if (!mIsVmAvailable || !mIsUserUnlocked) {
                Log.i(
                        TAG,
                        "not ready to unlock isVmAvailable="
                                + mIsVmAvailable
                                + " isUserUnlocked="
                                + mIsUserUnlocked);
                return;
            }

            Log.i(TAG, "signaling VM to unlock");
            try {
                if (mActiveVm != null) {
                    mActiveVm.onUserUnlocking(mUnlockedUserHandle);
                }
                if (mMigrationVm != null) {
                    mMigrationVm.onUserUnlocking(mUnlockedUserHandle);
                }
                mConsecutiveVmDataUnlockDoeErrorsLocked = 0;
                Log.i(TAG, "VM unlocked");
            } catch (DeadObjectException e) {
                mConsecutiveVmDataUnlockDoeErrorsLocked++;
                if (mConsecutiveVmDataUnlockDoeErrorsLocked
                        >= CONSECUTIVE_VM_DATA_UNLOCK_DOE_ERROR_THRESHOLD) {
                    // keep the vm on debug builds to surface the unlock issues
                    if (IS_DEBUG_BUILD) {
                        LogUtil.criticalError(
                                TAG,
                                "Saw at least "
                                        + CONSECUTIVE_VM_DATA_UNLOCK_DOE_ERROR_THRESHOLD
                                        + " consecutive DOE errors when trying to unlock vm data",
                                /* tr= */ null);
                    } else {
                        if (mActiveVm.deleteVm()) {
                            mConsecutiveVmDataUnlockDoeErrorsLocked = 0;
                            LogUtil.criticalError(
                                    TAG,
                                    "Deleted the VM due to consecutive DOE errors when trying to"
                                            + " unlock vm data",
                                    /* tr= */ null);
                        }
                    }
                }
                throw e;
            } catch (RemoteException e) {
                Log.e(TAG, "failed to signal VM to unlock", e);
                mConsecutiveVmDataUnlockDoeErrorsLocked = 0;
                throw e;
            }
        }
    }

    /**
     * Manually set the isolated storage service implemented by the apk to manage VM and pass VM
     * connections.
     *
     * <p>This API is exposed for testing purposes only. Not to be used in production settings.
     *
     * @param isolatedStorageService A mock isolated storage service that manages VM and pass VM
     *     connections.
     */
    @VisibleForTesting
    public void setIsolatedStorageServiceForTest(
            @NonNull IIsolatedStorageService isolatedStorageService) {
        mIsolatedStorageService = isolatedStorageService;
    }

    /**
     * Manually set the VM backend service to access icing.
     *
     * <p>This API is exposed for testing purposes only. Not to be used in production settings.
     *
     * @param vmBackend A mock VM backend that accesses icing.
     */
    @VisibleForTesting
    public void setVmBackendForTest(@NonNull VmBackend vmBackend) {
        mLock.lock();
        try {
            mActiveVm = vmBackend;
        } finally {
            mLock.unlock();
        }
    }

    void cleanUpConnection() {
        synchronized (mLock) {
            if (mIsolatedStorageServiceConnection != null) {
                cleanUpIsolatedStorageServiceConnection(mIsolatedStorageServiceConnection);
            }
        }
    }

    /** Deletes the active VM instance. */
    public void deleteActiveVm() {
        VmBackend vmBackend;
        synchronized (mLock) {
            if (mActiveVm == null) {
                return;
            }
            vmBackend = mActiveVm;
            mActiveVm = null;
        }
        if (vmBackend.deleteVm()) {
            Log.i(TAG, "Deleted the active VM");
        } else {
            Log.e(TAG, "Active VM not deleted");
        }
        vmBackend.cleanUpConnections();
    }

    /** Deletes the VM used for migration and sets the migration backend to NONE. */
    public void deleteMigrationVm() {
        VmBackend vmBackend;
        synchronized (mLock) {
            if (mMigrationVm == null) {
                return;
            }
            vmBackend = mMigrationVm;
            mMigrationVm = null;
            for (UserInstance userInstance : mUserInstancesLocked.values()) {
                userInstance.clearMigrationEngine();
            }
        }
        if (vmBackend.deleteVm()) {
            Log.i(TAG, "Deleted the migration VM");
        } else {
            Log.e(TAG, "Migration VM not deleted");
        }
        vmBackend.cleanUpConnections();
    }
}
