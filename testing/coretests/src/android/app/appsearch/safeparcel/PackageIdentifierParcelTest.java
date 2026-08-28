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

package android.app.appsearch.safeparcel;

import static com.google.common.truth.Truth.assertThat;

import static org.junit.Assert.assertThrows;

import android.os.Parcel;

import org.junit.Test;

public class PackageIdentifierParcelTest {
    @Test
    public void testConstructorsAndGetters_singleCert() {
        byte[] cert = new byte[] {1, 2, 3};
        PackageIdentifierParcel parcel = new PackageIdentifierParcel("com.pkg", cert);
        assertThat(parcel.getPackageName()).isEqualTo("com.pkg");
        assertThat(parcel.getSha256Certificate()).isEqualTo(cert);
        assertThat(parcel.getMultiSignerSha256Certificates()).isNull();
    }

    @Test
    public void testConstructorsAndGetters_multiCert() {
        byte[] cert1 = new byte[] {1, 2, 3};
        byte[] cert2 = new byte[] {4, 5, 6};
        PackageIdentifierParcel parcel =
                new PackageIdentifierParcel("com.pkg", new byte[][] {cert1, cert2});
        assertThat(parcel.getMultiSignerSha256Certificates())
                .isEqualTo(new byte[][] {cert1, cert2});
    }

    @Test
    public void testConstructor_nullElements_throwsNullPointerException() {
        assertThrows(
                NullPointerException.class,
                () -> new PackageIdentifierParcel("com.pkg", new byte[][] {new byte[] {1}, null}));
    }

    @Test
    public void testConstructor_nullCertificates_throwsIllegalArgumentException() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new PackageIdentifierParcel("com.pkg", null, null));
    }

    @Test
    public void testEqualsAndHashCode() {
        byte[] cert1 = new byte[] {1, 2, 3};
        byte[] cert2 = new byte[] {4, 5, 6};
        PackageIdentifierParcel p1 =
                new PackageIdentifierParcel("com.pkg", new byte[][] {cert1, cert2});
        PackageIdentifierParcel p2 =
                new PackageIdentifierParcel("com.pkg", new byte[][] {cert1, cert2});
        PackageIdentifierParcel p3 = new PackageIdentifierParcel("com.pkg", new byte[][] {cert1});

        assertThat(p1).isEqualTo(p2);
        assertThat(p1.hashCode()).isEqualTo(p2.hashCode());
        assertThat(p1).isNotEqualTo(p3);
    }

    @Test
    public void testParcelAndUnparcel_singleCert() {
        byte[] cert = new byte[] {10, 20};
        PackageIdentifierParcel expected = new PackageIdentifierParcel("com.example.pkg", cert);

        Parcel parcel = Parcel.obtain();
        try {
            expected.writeToParcel(parcel, /* flags= */ 0);
            parcel.setDataPosition(0);
            PackageIdentifierParcel actual =
                    PackageIdentifierParcel.CREATOR.createFromParcel(parcel);
            assertThat(actual).isEqualTo(expected);
            assertThat(actual.getSha256Certificate()).isEqualTo(cert);
            assertThat(actual.getMultiSignerSha256Certificates()).isNull();
        } finally {
            parcel.recycle();
        }
    }

    @Test
    public void testParcelAndUnparcel_multiCert() {
        byte[] cert1 = new byte[] {10, 20};
        byte[] cert2 = new byte[] {30, 40};
        byte[][] certs = new byte[][] {cert1, cert2};
        PackageIdentifierParcel expected = new PackageIdentifierParcel("com.example.pkg", certs);

        Parcel parcel = Parcel.obtain();
        try {
            expected.writeToParcel(parcel, /* flags= */ 0);
            parcel.setDataPosition(0);
            PackageIdentifierParcel actual =
                    PackageIdentifierParcel.CREATOR.createFromParcel(parcel);
            assertThat(actual).isEqualTo(expected);
            assertThat(actual.getSha256Certificate()).isEqualTo(cert1);
            assertThat(actual.getMultiSignerSha256Certificates()).isEqualTo(certs);
        } finally {
            parcel.recycle();
        }
    }
}
