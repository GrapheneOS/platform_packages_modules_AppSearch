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
import android.aiseal.AiSealManager;
import android.annotation.NonNull;
import android.app.appsearch.AppSearchResult;
import android.app.appsearch.exceptions.AppSearchException;
import android.os.Build;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.UserHandle;
import android.system.virtualmachine.VirtualMachineException;
import android.util.Log;

import com.android.isolated_storage_service.IIcingSearchEngine;
import com.android.isolated_storage_service.IIsolatedStorageService;
import com.android.server.appsearch.stats.VmInitializationStats;

/**
 * Backend implementation for the AISeal isolated storage service. This class handles VM
 * initialization, connection, and lifecycle events specifically for the AISeal engine.
 */
final class AiSealBackend implements VmBackend {
    private static final String TAG = "AppSearchAiSealBackend";
    private final IsolatedStorageServiceManager mManager;

    AiSealBackend(IsolatedStorageServiceManager manager) {
        mManager = manager;
    }

    @Override
    public void initialize(
            boolean forceVmRestart,
            int numRetriesForVmStart,
            int numRetriesForVmConnect,
            @VmInitializationStats.VmInitType int vmInitType)
            throws AppSearchException {
        if (mManager.mIsolatedStorageService == null
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            mManager.mAiSealManager = mManager.mContext.getSystemService(AiSealManager.class);
            if (mManager.mAiSealManager == null) {
                throw new AppSearchException(
                        AppSearchResult.RESULT_INTERNAL_ERROR, "Unable to get AiSealManager");
            }
        }
        if (mManager.mVmIsolatedStorageServiceLocked == null) {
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
        if (mManager.mAiSealManager == null) {
            Log.e(TAG, "AISeal is not available.");
            return false;
        }
        if (mManager.mVmIsolatedStorageServiceLocked == null
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            IBinder iBinder =
                    mManager.mAiSealManager.connectService(
                            IsolatedStorageServiceManager.ISOLATED_STORAGE_AISEAL_SERVICE);
            if (iBinder == null) {
                throw new NullPointerException("Null binder when connecting to VM");
            }
            mManager.mVmIsolatedStorageServiceLocked =
                    IIsolatedStorageService.Stub.asInterface(iBinder);
            iBinder.linkToDeath(mManager.mVmIsolatedStorageServiceDeathRecipient, /* flags= */ 0);
            mManager.mVmUnlocker.onVmAvailable();
            if (mManager.mVmIsolatedStorageServiceLocked == null) {
                Log.e(TAG, "Failed to connect to vm");
                return false;
            }
        }
        Log.i(TAG, "Connected to VM!");
        return true;
    }

    @Override
    public void removeIcingConnection(@NonNull UserHandle userHandle) throws RemoteException {
        if (mManager.mVmIsolatedStorageServiceLocked != null) {
            mManager.mVmIsolatedStorageServiceLocked.removeIcingConnection(
                    userHandle.getIdentifier());
        }
    }

    @Override
    @NonNull
    public IIcingSearchEngine getOrCreateIcingConnection(@NonNull UserHandle userHandle)
            throws RemoteException, AppSearchException {
        if (mManager.mVmIsolatedStorageServiceLocked == null) {
            throw new AppSearchException(
                    android.app.appsearch.AppSearchResult.RESULT_INTERNAL_ERROR,
                    "AISeal not connected");
        }
        return mManager.mVmIsolatedStorageServiceLocked.getOrCreateIcingConnection(
                userHandle.getIdentifier());
    }

    @Override
    public void cleanUpOldVms() throws RemoteException {
        // TODO(b/494310621): Check with AiSeal team if they have a need / APIs for this.

    }

    @Override
    public boolean deleteVm() {
        // TODO(b/494310621): Delete AiSeal VM if not needed anymore.
        // Returning true without triggering deletion until AiSeal has APIs to delete the VM.
        return true;
    }

    @Override
    public void checkVmStatus() throws RemoteException {
        if (mManager.mVmIsolatedStorageServiceLocked != null) {
            Log.i(TAG, "Isolated storage service is connected");
        } else {
            Log.i(TAG, "Isolated storage service not connected");
        }
    }
}
