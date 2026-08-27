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

package com.android.server.appsearch.appsindexer;

import static com.google.common.truth.Truth.assertThat;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.app.appsearch.testutil.AppSearchTestUtils;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.platform.test.annotations.RequiresFlagsDisabled;
import android.platform.test.annotations.RequiresFlagsEnabled;

import com.android.appsearch.flags.Flags;
import com.android.server.appsearch.util.PackageManagerUtil;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;

import java.security.MessageDigest;
import java.util.List;

public class PackageManagerUtilTest {
    @Rule public final RuleChain mRuleChain = AppSearchTestUtils.createCommonTestRules();

    private Context mContext;
    private PackageManager mMockPackageManager;

    @Before
    public void setUp() {
        mMockPackageManager = mock(PackageManager.class);
        mContext = mock(Context.class);
        when(mContext.getPackageManager()).thenReturn(mMockPackageManager);
    }

    @Test
    public void testHasSigningCertificates_nullOrEmpty_returnsFalse() {
        assertThat(PackageManagerUtil.hasSigningCertificates(mContext, "com.pkg", null)).isFalse();
        assertThat(PackageManagerUtil.hasSigningCertificates(mContext, "com.pkg", List.of()))
                .isFalse();
    }

    @Test
    @RequiresFlagsEnabled(Flags.FLAG_ENABLE_APPS_INDEXER_MULTI_CERT)
    public void testHasSigningCertificates_singleCert_delegatesToPackageManager() {
        byte[] cert = new byte[] {1, 2, 3};
        when(mMockPackageManager.hasSigningCertificate(
                        eq("com.pkg"), eq(cert), eq(PackageManager.CERT_INPUT_SHA256)))
                .thenReturn(true);

        assertThat(PackageManagerUtil.hasSigningCertificates(mContext, "com.pkg", List.of(cert)))
                .isTrue();
    }

    @Test
    @RequiresFlagsDisabled(Flags.FLAG_ENABLE_APPS_INDEXER_MULTI_CERT)
    public void testHasSigningCertificates_flagDisabled_delegatesFirstCert() {
        byte[] cert1 = new byte[] {1, 2, 3};
        byte[] cert2 = new byte[] {4, 5, 6};
        when(mMockPackageManager.hasSigningCertificate(
                        eq("com.pkg"), eq(cert1), eq(PackageManager.CERT_INPUT_SHA256)))
                .thenReturn(true);

        assertThat(
                        PackageManagerUtil.hasSigningCertificates(
                                mContext, "com.pkg", List.of(cert1, cert2)))
                .isTrue();
    }

    @Test
    @RequiresFlagsEnabled(Flags.FLAG_ENABLE_APPS_INDEXER_MULTI_CERT)
    public void testHasSigningCertificates_multiCertMatching_returnsTrue() throws Exception {
        byte[] rawSig1 = new byte[] {1, 2, 3};
        byte[] rawSig2 = new byte[] {4, 5, 6};
        byte[] cert1 = MessageDigest.getInstance("SHA-256").digest(rawSig1);
        byte[] cert2 = MessageDigest.getInstance("SHA-256").digest(rawSig2);

        PackageInfo pkgInfo =
                TestUtils.createFakePackageInfoWithMultipleCertificates(
                        0, new Signature[] {new Signature(rawSig1), new Signature(rawSig2)});
        when(mMockPackageManager.getPackageInfo(eq("com.pkg"), anyInt())).thenReturn(pkgInfo);

        // Matching in same order
        assertThat(
                        PackageManagerUtil.hasSigningCertificates(
                                mContext, "com.pkg", List.of(cert1, cert2)))
                .isTrue();
        // Matching in reversed order (set-equality)
        assertThat(
                        PackageManagerUtil.hasSigningCertificates(
                                mContext, "com.pkg", List.of(cert2, cert1)))
                .isTrue();
    }

    @Test
    @RequiresFlagsEnabled(Flags.FLAG_ENABLE_APPS_INDEXER_MULTI_CERT)
    public void testHasSigningCertificates_multiCertMismatch_returnsFalse() throws Exception {
        byte[] rawSig1 = new byte[] {1, 2, 3};
        byte[] rawSig2 = new byte[] {4, 5, 6};
        byte[] cert1 = MessageDigest.getInstance("SHA-256").digest(rawSig1);
        byte[] certMismatch = new byte[] {9, 9, 9};

        PackageInfo pkgInfo =
                TestUtils.createFakePackageInfoWithMultipleCertificates(
                        0, new Signature[] {new Signature(rawSig1), new Signature(rawSig2)});
        when(mMockPackageManager.getPackageInfo(eq("com.pkg"), anyInt())).thenReturn(pkgInfo);

        // Certificate content mismatch
        assertThat(
                        PackageManagerUtil.hasSigningCertificates(
                                mContext, "com.pkg", List.of(cert1, certMismatch)))
                .isFalse();
        // Duplicate expected certificate (bijective check ensures length and uniqueness match)
        assertThat(
                        PackageManagerUtil.hasSigningCertificates(
                                mContext, "com.pkg", List.of(cert1, cert1)))
                .isFalse();
    }

    @Test
    @RequiresFlagsEnabled(Flags.FLAG_ENABLE_APPS_INDEXER_MULTI_CERT)
    public void testHasSigningCertificates_lengthMismatch_returnsFalse() throws Exception {
        byte[] rawSig1 = new byte[] {1, 2, 3};
        byte[] cert1 = MessageDigest.getInstance("SHA-256").digest(rawSig1);

        PackageInfo pkgInfo =
                TestUtils.createFakePackageInfoWithMultipleCertificates(
                        0, new Signature[] {new Signature(rawSig1)});
        when(mMockPackageManager.getPackageInfo(eq("com.pkg"), anyInt())).thenReturn(pkgInfo);

        // Expected 2 certs, actual has 1 cert
        assertThat(
                        PackageManagerUtil.hasSigningCertificates(
                                mContext, "com.pkg", List.of(cert1, new byte[] {4, 5, 6})))
                .isFalse();
    }

    @Test
    @RequiresFlagsEnabled(Flags.FLAG_ENABLE_APPS_INDEXER_MULTI_CERT)
    public void testHasSigningCertificates_packageNotFound_returnsFalse() throws Exception {
        when(mMockPackageManager.getPackageInfo(eq("com.pkg"), anyInt()))
                .thenThrow(new PackageManager.NameNotFoundException());

        assertThat(
                        PackageManagerUtil.hasSigningCertificates(
                                mContext, "com.pkg", List.of(new byte[] {1}, new byte[] {2})))
                .isFalse();
    }

    @Test
    @RequiresFlagsEnabled(Flags.FLAG_ENABLE_APPS_INDEXER_MULTI_CERT)
    public void testHasSigningCertificates_nullSigningInfo_returnsFalse() throws Exception {
        PackageInfo pkgInfo = new PackageInfo();
        pkgInfo.packageName = "com.pkg";
        pkgInfo.signingInfo = null;
        when(mMockPackageManager.getPackageInfo(eq("com.pkg"), anyInt())).thenReturn(pkgInfo);

        assertThat(
                        PackageManagerUtil.hasSigningCertificates(
                                mContext, "com.pkg", List.of(new byte[] {1}, new byte[] {2})))
                .isFalse();
    }
}
