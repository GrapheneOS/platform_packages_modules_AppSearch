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

import android.aiseal.AiSealException;
import android.annotation.NonNull;
import android.app.appsearch.AppSearchResult;
import android.app.appsearch.exceptions.AppSearchException;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.UserHandle;
import android.system.virtualmachine.VirtualMachineException;
import android.util.Log;

import com.android.internal.annotations.GuardedBy;
import com.android.isolated_storage_service.IIcingSearchEngine;
import com.android.isolated_storage_service.IIsolatedStorageService;
import com.android.server.appsearch.stats.VmInitializationStats;

/**
 * Backend implementation for the Aegis isolated storage service. This class handles VM
 * initialization, connection, and lifecycle events specifically for the Aegis engine.
 */
final class AegisBackend implements VmBackend {
    private static final String TAG = "AppSearchAegisBackend";
    private final IsolatedStorageServiceManager mManager;

    private final Object mLock = new Object();

    @GuardedBy("mLock")
    IIsolatedStorageService mVmIsolatedStorageServiceLocked;

    final VmIsolatedStorageServiceDeathRecipient mVmIsolatedStorageServiceDeathRecipient =
            new VmIsolatedStorageServiceDeathRecipient();

    AegisBackend(IsolatedStorageServiceManager manager) {
        mManager = manager;
    }

    private boolean isVmConnected() {
        synchronized (mLock) {
            return mVmIsolatedStorageServiceLocked != null;
        }
    }

    @Override
    public void initialize(
            boolean forceVmRestart,
            int numRetriesForVmStart,
            int numRetriesForVmConnect,
            @VmInitializationStats.VmInitType int vmInitType)
            throws AppSearchException {
        if (mManager.mIsolatedStorageService == null) {
            mManager.bindIsolatedStorageServiceLocked();
        }
        if (!isVmConnected()) {
            VmInitializationStats.Builder statsBuilder =
                    new VmInitializationStats.Builder(vmInitType);
            try {
                mManager.connectToVmIsolatedStorageServiceLocked(
                        forceVmRestart, numRetriesForVmStart, numRetriesForVmConnect, statsBuilder);
            } finally {
                if (mManager.mLogger != null) {
                    mManager.mLogger.logStats(statsBuilder.build());
                }
            }
        }
    }

    @Override
    public boolean connectService()
            throws RemoteException, AppSearchException, VirtualMachineException, AiSealException {
        if (mManager.mIsolatedStorageService == null) {
            Log.e(TAG, "Isolated storage is not available.");
            return false;
        }
        if (!isVmConnected()) {
            IBinder iBinder = mManager.connectToIsolatedStorageServiceVmBinderLocked();
            if (iBinder == null) {
                throw new NullPointerException("Null binder when connecting to VM");
            }
            synchronized (mLock) {
                mVmIsolatedStorageServiceLocked = IIsolatedStorageService.Stub.asInterface(iBinder);
                if (mVmIsolatedStorageServiceLocked == null) {
                    Log.e(TAG, "Failed to connect to vm");
                    return false;
                }
            }
            iBinder.linkToDeath(mVmIsolatedStorageServiceDeathRecipient, /* flags= */ 0);
            mManager.mVmUnlocker.onVmAvailable();
        }
        Log.i(TAG, "Connected to VM!");
        return true;
    }

    @Override
    public IIsolatedStorageService getVmIsolatedStorageService() {
        synchronized (mLock) {
            return mVmIsolatedStorageServiceLocked;
        }
    }

    @Override
    public void removeIcingConnection(@NonNull UserHandle userHandle) throws RemoteException {
        IIsolatedStorageService service = getVmIsolatedStorageService();
        if (service != null) {
            service.removeIcingConnection(userHandle.getIdentifier());
        }
    }

    @Override
    @NonNull
    public IIcingSearchEngine getOrCreateIcingConnection(@NonNull UserHandle userHandle)
            throws RemoteException, AppSearchException {
        IIsolatedStorageService service = getVmIsolatedStorageService();
        if (service == null) {
            throw new AppSearchException(AppSearchResult.RESULT_INTERNAL_ERROR, "VM not connected");
        }
        return service.getOrCreateIcingConnection(
                userHandle.getIdentifier(), /* usePerUserStorage= */ false);
    }

    @Override
    public void cleanUpOldVms() throws RemoteException {
        if (mManager.mIsolatedStorageService != null) {
            mManager.mIsolatedStorageService.cleanUpOldVms();
        }
    }

    @Override
    public boolean deleteVm() {
        try {
            return mManager.mIsolatedStorageService != null
                    && mManager.mIsolatedStorageService.deleteVm();
        } catch (RemoteException e) {
            return false;
        }
    }

    @Override
    public int getVmStatus() throws RemoteException {
        if (mManager.mIsolatedStorageService != null) {
            int status = mManager.mIsolatedStorageService.getVmStatus();
            Log.i(TAG, "Isolated storage service VM status: " + status);
            return status;
        } else {
            Log.i(TAG, "Isolated storage service not connected");
            return -1;
        }
    }

    @Override
    public void onUserUnlocking(@NonNull UserHandle userHandle) throws RemoteException {
        IIsolatedStorageService service = getVmIsolatedStorageService();
        if (service != null) {
            service.onUserUnlocking(userHandle.getIdentifier(), /* usePerUserStorage= */ false);
        } else {
            Log.i(TAG, "Isolated storage VM service not connected");
        }
    }

    final class VmIsolatedStorageServiceDeathRecipient implements IBinder.DeathRecipient {
        @Override
        public void binderDied() {
            Log.w(TAG, "binderDied: VmIsolatedStorageService");
            synchronized (mLock) {
                mVmIsolatedStorageServiceLocked = null;
            }
            mManager.onVmIsolatedStorageServiceDied();
        }
    }

    @Override
    public void cleanUpConnections() {
        mManager.cleanUpConnection();
    }
}
