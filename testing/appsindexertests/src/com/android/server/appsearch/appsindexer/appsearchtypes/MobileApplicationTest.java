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

package com.android.server.appsearch.appsindexer.appsearchtypes;

import static com.google.common.truth.Truth.assertThat;

import static org.junit.Assert.assertThrows;

import android.app.appsearch.GenericDocument;

import org.junit.Test;

public class MobileApplicationTest {
    @Test
    public void testMobileApplication_certificatesGetters() {
        byte[] legacyCert = new byte[] {1, 2, 3};
        byte[][] currentCerts = new byte[][] {new byte[] {1, 2, 3}, new byte[] {4, 5, 6}};

        MobileApplication app =
                new MobileApplication.Builder("com.pkg", legacyCert, currentCerts)
                        .setDisplayName("Test App")
                        .build();

        assertThat(app.getPackageName()).isEqualTo("com.pkg");
        assertThat(app.getSha256Certificate()).isEqualTo(legacyCert);
        assertThat(app.getSha256CertificatesCurrent()).isEqualTo(currentCerts);
    }

    @Test
    public void testMobileApplication_nullCertificatesFallback() {
        byte[][] currentCerts = new byte[][] {new byte[] {1, 2, 3}};
        MobileApplication app =
                new MobileApplication.Builder("com.pkg", null, currentCerts).build();

        assertThat(app.getSha256Certificate()).isEmpty();
        assertThat(app.getSha256CertificatesCurrent()).isEqualTo(currentCerts);
    }

    @Test
    public void testMobileApplication_setSha256CertificatesCurrent_varargs() {
        byte[] cert1 = new byte[] {1, 2, 3};
        byte[] cert2 = new byte[] {4, 5, 6};
        MobileApplication app =
                new MobileApplication.Builder(
                                "com.pkg",
                                /* sha256Certificate= */ null,
                                new byte[][] {cert1})
                        .setSha256CertificatesCurrent(cert1, cert2)
                        .build();

        assertThat(app.getSha256CertificatesCurrent()).isEqualTo(new byte[][] {cert1, cert2});
    }

    @Test
    public void testMobileApplication_setSha256CertificatesCurrent_nullThrows() {
        assertThrows(
                NullPointerException.class,
                () ->
                        new MobileApplication.Builder(
                                        "com.pkg",
                                        /* sha256Certificate= */ null,
                                        new byte[][] {{1}})
                                .setSha256CertificatesCurrent((byte[][]) null));
    }

    @Test
    public void testMobileApplication_fromGenericDocument_multiCert() {
        byte[] legacyCert = new byte[] {1, 2, 3};
        byte[][] currentCerts = new byte[][] {new byte[] {1, 2, 3}, new byte[] {4, 5, 6}};

        MobileApplication app =
                new MobileApplication.Builder("com.pkg", legacyCert, currentCerts)
                        .setDisplayName("Test App")
                        .build();

        MobileApplication rebuiltApp = new MobileApplication(app);

        assertThat(rebuiltApp.getPackageName()).isEqualTo("com.pkg");
        assertThat(rebuiltApp.getSha256Certificate()).isEqualTo(legacyCert);
        assertThat(rebuiltApp.getSha256CertificatesCurrent()).isEqualTo(currentCerts);
    }

    @Test
    public void testMobileApplication_fromGenericDocument_legacyBuilder_populatesBothCerts() {
        byte[] legacyCert = new byte[] {1, 2, 3};
        MobileApplication app = new MobileApplication.Builder("com.pkg", legacyCert).build();

        MobileApplication rebuiltApp = new MobileApplication(app);

        assertThat(rebuiltApp.getPackageName()).isEqualTo("com.pkg");
        assertThat(rebuiltApp.getSha256Certificate()).isEqualTo(legacyCert);
        assertThat(rebuiltApp.getSha256CertificatesCurrent()).isEqualTo(new byte[][] {legacyCert});
    }

    @Test
    public void testMobileApplication_fromGenericDocument_legacyCertOnly_currentCertsEmpty() {
        byte[] legacyCert = new byte[] {1, 2, 3};
        GenericDocument legacyDoc =
                new GenericDocument.Builder<>(
                                MobileApplication.APPS_NAMESPACE,
                                "com.pkg",
                                MobileApplication.getSchemaNameForPackage("com.pkg"))
                        .setPropertyBytes(
                                MobileApplication.DEPRECATED_APP_PROPERTY_SHA256_CERTIFICATE,
                                legacyCert)
                        .build();

        MobileApplication rebuiltApp = new MobileApplication(legacyDoc);

        assertThat(rebuiltApp.getPackageName()).isEqualTo("com.pkg");
        assertThat(rebuiltApp.getSha256Certificate()).isEqualTo(legacyCert);
        assertThat(rebuiltApp.getSha256CertificatesCurrent()).isEmpty();
    }
}
