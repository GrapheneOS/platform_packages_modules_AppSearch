/*
 * Copyright 2026 The Android Open Source Project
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

package android.app.appsearch;

import static com.google.common.truth.Truth.assertThat;

import static org.junit.Assert.assertThrows;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class PackageIdentifierTest {

    @Test
    public void testPackageIdentifier_singleCert() {
        byte[] cert = new byte[] {0x1, 0x2, 0x3};
        PackageIdentifier pkgId = new PackageIdentifier("com.example.app", cert);

        assertThat(pkgId.getPackageName()).isEqualTo("com.example.app");
        assertThat(pkgId.getSha256Certificate()).isEqualTo(cert);
        assertThat(pkgId.getMultiSignerSha256Certificates()).isEmpty();
    }

    @Test
    public void testPackageIdentifier_multiCert() {
        byte[] cert1 = new byte[] {0x1, 0x2};
        byte[] cert2 = new byte[] {0x3, 0x4};
        List<byte[]> certs = List.of(cert1, cert2);

        PackageIdentifier pkgId = new PackageIdentifier("com.example.app", certs);

        assertThat(pkgId.getPackageName()).isEqualTo("com.example.app");
        assertThat(pkgId.getSha256Certificate()).isEqualTo(cert1);
        assertThat(pkgId.getMultiSignerSha256Certificates()).hasSize(2);
        assertThat(pkgId.getMultiSignerSha256Certificates().get(0)).isEqualTo(cert1);
        assertThat(pkgId.getMultiSignerSha256Certificates().get(1)).isEqualTo(cert2);
    }

    @Test
    public void testPackageIdentifier_emptyCertList_throwsException() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new PackageIdentifier("com.example.app", List.of()));
    }

    @Test
    public void testPackageIdentifier_nullCertInList_throwsException() {
        List<byte[]> certsWithNull = Arrays.asList(new byte[] {0x1}, null);
        assertThrows(
                NullPointerException.class,
                () -> new PackageIdentifier("com.example.app", certsWithNull));
    }

    @Test
    public void testPackageIdentifier_equalsAndHashCode() {
        byte[] cert1 = new byte[] {0x1, 0x2};
        byte[] cert2 = new byte[] {0x3, 0x4};

        PackageIdentifier pkgId1 = new PackageIdentifier("com.example.app", List.of(cert1, cert2));
        PackageIdentifier pkgId2 = new PackageIdentifier("com.example.app", List.of(cert1, cert2));
        PackageIdentifier pkgId3 = new PackageIdentifier("com.example.app", List.of(cert1));

        assertThat(pkgId1).isEqualTo(pkgId2);
        assertThat(pkgId1.hashCode()).isEqualTo(pkgId2.hashCode());
        assertThat(pkgId1).isNotEqualTo(pkgId3);
    }

    @Test
    public void testPackageIdentifier_defensiveCopy() {
        byte[] cert1 = new byte[] {0x1, 0x2};
        byte[] cert2 = new byte[] {0x3, 0x4};
        List<byte[]> certs = List.of(cert1, cert2);

        PackageIdentifier pkgId = new PackageIdentifier("com.example.app", certs);
        List<byte[]> retrievedCerts = pkgId.getMultiSignerSha256Certificates();

        // Mutating the returned array should not affect the PackageIdentifier
        retrievedCerts.get(0)[0] = 0x9;
        assertThat(pkgId.getMultiSignerSha256Certificates().get(0)[0]).isEqualTo(0x1);
    }
}
