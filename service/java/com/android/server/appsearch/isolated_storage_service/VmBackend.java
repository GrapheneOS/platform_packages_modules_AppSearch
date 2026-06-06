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
import android.app.appsearch.exceptions.AppSearchException;
import android.os.RemoteException;
import android.os.UserHandle;
import android.system.virtualmachine.VirtualMachineException;

import com.android.isolated_storage_service.IIcingSearchEngine;
import com.android.isolated_storage_service.IIsolatedStorageService;
import com.android.server.appsearch.stats.VmInitializationStats;

/** Interface representing a backend for Isolated Storage VM. */
public interface VmBackend {
    /**
     * Initializes the backend.
     *
     * <p>Note: Callers must invoke {@code initialize} before interacting with other methods in this
     * interface.
     *
     * @param forceVmRestart Whether to force restarting the VM.
     * @param numRetriesForVmStart Number of retries when starting the VM.
     * @param numRetriesForVmConnect Number of retries when connecting to the VM.
     * @param vmInitType Type of vm initialization.
     * @throws AppSearchException if an error occurs during initialization.
     */
    // TODO(b/465465109): Track state of VM and throw IllegalStateException if
    //  rest of the methods are called without calling initialize.
    void initialize(
            boolean forceVmRestart,
            int numRetriesForVmStart,
            int numRetriesForVmConnect,
            @VmInitializationStats.VmInitType int vmInitType)
            throws AppSearchException;

    /**
     * Attempts to connect to the backend service.
     *
     * @return true if successfully connected or already connected. Returns false if the underlying
     *     service manager (e.g., IsolatedStorageService or AiSealManager) is unavailable, meaning a
     *     connection cannot be attempted.
     * @throws NullPointerException if a connection is attempted but a null binder is returned.
     * @throws Exception if any other error occurs while establishing the connection (e.g.,
     *     RemoteException during binder linkage).
     */
    boolean connectService()
            throws RemoteException, AppSearchException, VirtualMachineException, AiSealException;

    /**
     * Returns the isolated storage service for the backend.
     *
     * @return the IIsolatedStorageService instance for the backend or null if the backend is not
     *     connected (i.e., {@link #connectService()} was not successfully called).
     */
    IIsolatedStorageService getVmIsolatedStorageService();

    /**
     * Removes the icing connection for the specified user.
     *
     * <p>This method silently does nothing if {@link #connectService()} has not been successfully
     * called yet. Once an icing connection is removed, the underlying server-side object is
     * destroyed. Any existing {@link IIcingSearchEngine} references previously handed out by {@link
     * #getOrCreateIcingConnection(UserHandle)} will become invalid; subsequent calls on those old
     * references will throw a {@link RemoteException} (e.g., DeadObjectException).
     *
     * <p>To restore functionality after removal, the caller must obtain a fresh connection by
     * calling {@link #getOrCreateIcingConnection(UserHandle)} again.
     *
     * @param userHandle the user handle.
     * @throws RemoteException if a binder error occurs during the removal process.
     */
    void removeIcingConnection(@NonNull UserHandle userHandle) throws RemoteException;

    /**
     * Gets or creates the icing connection for the specified user.
     *
     * <p>Returns a new or existing {@link IIcingSearchEngine} interface for the given user. If
     * {@link #removeIcingConnection(UserHandle)} was previously called, this method will create and
     * return a brand new connection interface, and any previous interface references should be
     * discarded.
     *
     * @param userHandle the user handle.
     * @return the IIcingSearchEngine instance for the given user.
     * @throws RemoteException if a binder error occurs.
     * @throws AppSearchException if the underlying service is not connected (i.e., {@link
     *     #connectService()} was not successfully called) or a general app search error occurs.
     */
    @NonNull
    IIcingSearchEngine getOrCreateIcingConnection(@NonNull UserHandle userHandle)
            throws RemoteException, AppSearchException;

    /**
     * Cleans up orphaned or stale VM instances and directories left over from previous boots,
     * crashes, or interrupted migrations. This is typically called exactly once per user unlock
     * during the initialization phase of the IsolatedStorageServiceManager.
     *
     * @throws RemoteException if a binder error occurs.
     */
    void cleanUpOldVms() throws RemoteException;

    /**
     * Deletes the VM associated with this backend.
     *
     * <p>If the VM is successfully deleted, the VM is stopped and its data is wiped. Subsequent
     * calls to other methods that communicate with the VM (like {@link
     * #getOrCreateIcingConnection(UserHandle)} or {@link #removeIcingConnection(UserHandle)}) will
     * throw a {@link RemoteException} (typically a DeadObjectException) because the binder
     * connection to the VM will be severed. To recover, the caller must reconnect to the service
     * using {@link #connectService()}.
     *
     * @return true if the VM was deleted successfully, false otherwise.
     */
    boolean deleteVm();

    /**
     * Checks and logs the status of VM.
     *
     * <p>Intended to be called periodically (e.g., via a scheduled executor) to monitor the ongoing
     * health and connection status of the VM backend. It throws RemoteException if the binder
     * connection has died.
     *
     * @throws RemoteException if a binder error occurs.
     */
    void checkVmStatus() throws RemoteException;

    /**
     * Notifies the backend that the user has unlocked the device.
     *
     * <p>This is used to signal the backend to unlock the VM and make it available for use.
     *
     * @throws RemoteException if a binder error occurs.
     */
    void onUserUnlocking(@NonNull UserHandle userHandle) throws RemoteException;
}
