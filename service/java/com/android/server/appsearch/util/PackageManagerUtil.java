/*
 * Copyright (C) 2023 The Android Open Source Project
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

package com.android.server.appsearch.util;

import android.annotation.Hide;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PackageManager.NameNotFoundException;
import android.content.pm.Signature;
import android.os.Build;
import android.util.ArraySet;

import com.android.appsearch.flags.Flags;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/** Utility to verify if the package is signed with correct certificates. */
@Hide
public final class PackageManagerUtil {

    /**
     * Verifies if the callingPackage has correct matching certificate.
     *
     * <p>For Pre-P devices, this matches with a single byte-array corresponding to the oldest
     * available signature. For P+ devices, it used existing PackageManager's hasSigningCertificate
     * implementation that takes rotation history in account.
     *
     * @param context Context of the calling app.
     * @param packageName package whose signing certificates to check
     * @param sha256cert sha256 of the signing certificate for which to search
     * @return true if this package was or is signed by exactly the certificate with SHA-256 as
     *     {@code sha256cert}
     */
    public static boolean hasSigningCertificate(
            Context context, String packageName, byte[] sha256cert) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return hasSigningCertificateBelowP(context, packageName, sha256cert);
        }

        return context.getPackageManager()
                .hasSigningCertificate(packageName, sha256cert, PackageManager.CERT_INPUT_SHA256);
    }

    /**
     * Verifies if the package has matching certificate(s).
     *
     * <p>When {@code expectedSha256Certs} contains a single certificate, this delegates to {@link
     * #hasSigningCertificate} to utilize PackageManager's rotation-aware check. When multiple
     * certificates are provided (for multi-signer apps), this performs exact set-equality matching
     * against the package's active signing certificates.
     *
     * @param context Context of the calling app.
     * @param packageName Package whose signing certificates to check.
     * @param expectedSha256Certs SHA-256 certificate digests to match against.
     * @return true if the package matches the expected certificate(s).
     */
    public static boolean hasSigningCertificates(
            Context context, String packageName, List<byte[]> expectedSha256Certs) {
        if (expectedSha256Certs == null || expectedSha256Certs.isEmpty()) {
            return false;
        }
        if (!Flags.enableAppsIndexerMultiCert() || expectedSha256Certs.size() == 1) {
            return hasSigningCertificate(context, packageName, expectedSha256Certs.get(0));
        }
        PackageInfo packageInfo;
        try {
            packageInfo =
                    context.getPackageManager()
                            .getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES);
        } catch (NameNotFoundException e) {
            return false;
        }
        byte[][] actualCerts = getCurrentMultiSignerCertificates(packageInfo);
        if (actualCerts == null || actualCerts.length != expectedSha256Certs.size()) {
            return false;
        }
        // Wrap byte arrays in ByteBuffer to enable content-based equals/hashCode comparison in
        // ArraySet.
        Set<ByteBuffer> actualCertSet = new ArraySet<>(actualCerts.length);
        for (int i = 0; i < actualCerts.length; i++) {
            actualCertSet.add(ByteBuffer.wrap(actualCerts[i]));
        }
        Set<ByteBuffer> expectedCertSet = new ArraySet<>(expectedSha256Certs.size());
        for (int i = 0; i < expectedSha256Certs.size(); i++) {
            expectedCertSet.add(ByteBuffer.wrap(expectedSha256Certs.get(i)));
        }
        return actualCertSet.equals(expectedCertSet);
    }

    /**
     * Extracts active SHA-256 certificate digests from the given {@link PackageInfo}, or returns
     * null if signing info is not available.
     */
    private static byte[][] getCurrentMultiSignerCertificates(PackageInfo packageInfo) {
        if (packageInfo == null
                || packageInfo.signingInfo == null
                || !packageInfo.signingInfo.hasMultipleSigners()) {
            return null;
        }
        Signature[] signatures = packageInfo.signingInfo.getApkContentsSigners();
        if (signatures == null || signatures.length == 0) {
            return null;
        }
        byte[][] certs = new byte[signatures.length][];
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (int i = 0; i < signatures.length; i++) {
                certs[i] = md.digest(signatures[i].toByteArray());
            }
        } catch (NoSuchAlgorithmException e) {
            return null;
        }
        return certs;
    }

    private static boolean hasSigningCertificateBelowP(
            Context context, String packageName, byte[] sha256cert) {
        PackageInfo packageInfo;
        try {
            packageInfo =
                    context.getPackageManager()
                            .getPackageInfo(packageName, PackageManager.GET_SIGNATURES);
        } catch (NameNotFoundException e) {
            throw new IllegalArgumentException("Given package does not exist on device!");
        }
        if (packageInfo == null) {
            return false;
        }

        // Verification of an android application requires set-equals matching, to avoid known
        // security vulnerabilities a certificate hash will only be matched when exactly one
        // certificate is present. See http://issuetracker.google.com/36992561 for more information.
        try {
            Signature[] signatures = packageInfo.signatures;
            if (signatures != null && signatures.length == 1) {
                byte[] certificate =
                        MessageDigest.getInstance(/* algorithm= */ "SHA-256")
                                .digest(signatures[0].toByteArray());
                return Arrays.equals(certificate, sha256cert);
            }
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalArgumentException("Provided SHA-256 implementation is invalid!");
        }
        return false;
    }

    private PackageManagerUtil() {}
}
