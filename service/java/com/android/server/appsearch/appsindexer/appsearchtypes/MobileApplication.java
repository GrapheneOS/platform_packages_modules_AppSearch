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

import static com.android.server.appsearch.appsindexer.AppFunctionsIndexerUtil.isHandlingMultipleAppFunctionXmlEnabled;

import android.annotation.CurrentTimeMillisLong;
import android.annotation.Hide;
import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.appsearch.AppSearchSchema;
import android.app.appsearch.GenericDocument;
import android.net.Uri;

import com.android.internal.annotations.VisibleForTesting;

import java.util.Objects;

/**
 * Represents a installed app to enable searching using name, nicknames, and package name>
 */
@Hide
public class MobileApplication extends GenericDocument {

    private static final String TAG = "AppSearchMobileApplication";

    public static final String SCHEMA_TYPE = "builtin:MobileApplication";
    public static final String APPS_NAMESPACE = "apps";

    public static final String APP_PROPERTY_PACKAGE_NAME = "packageName";
    public static final String APP_PROPERTY_DISPLAY_NAME = "displayName";
    public static final String APP_PROPERTY_ALTERNATE_NAMES = "alternateNames";
    public static final String APP_PROPERTY_ICON_URI = "iconUri";

    /**
     * @deprecated Use {@link #APP_PROPERTY_SHA256_CERTIFICATES_CURRENT} instead. This property is
     *     deprecated but will continue to be populated with the oldest signing certificate for
     *     backward compatibility.
     */
    @Deprecated
    public static final String DEPRECATED_APP_PROPERTY_SHA256_CERTIFICATE = "sha256Certificate";

    /** Stores the current active signing certificates of the application. */
    public static final String APP_PROPERTY_SHA256_CERTIFICATES_CURRENT =
            "sha256CertificatesCurrent";

    public static final String APP_PROPERTY_UPDATED_TIMESTAMP = "updatedTimestamp";
    public static final String APP_PROPERTY_CLASS_NAME = "className";

    /**
     * Store the service state for each app function service in the app as {@link
     * AppFunctionServiceState}.
     */
    public static final String APP_PROPERTY_APP_FUNCTION_SERVICE_STATES =
            "appFunctionServiceStates";

    /**
     * @deprecated Use {@link APP_PROPERTY_APP_FUNCTION_SERVICE_STATES} instead. On devices running
     *     {@link android.os.Build.VERSION_CODES#CINNAMON_BUN} and higher, this property will not be
     *     set.
     */
    public static final String APP_PROPERTY_IS_APP_FUNCTION_SERVICE_ENABLED =
            "isAppFunctionServiceEnabled";

    /** Returns a per-app schema name. */
    @VisibleForTesting
    public static String getSchemaNameForPackage(@NonNull String pkg) {
        return SCHEMA_TYPE + "-" + Objects.requireNonNull(pkg);
    }

    /**
     * Returns a MobileApplication {@link AppSearchSchema} for the a package.
     *
     * <p>This is necessary as the base schema and the per-app schemas share all the same
     * properties. However, we cannot easily modify the base schema to create a per-app schema. So
     * instead, to create the base schema we call this method with a blank AppSearchSchema with a
     * schema type of SCHEMA_TYPE. For per-app schemas, we set the schema type to a per-app schema
     * type, add a parent type of SCHEMA_TYPE, then add the properties.
     *
     * @param packageName The package name to create a schema for. Will create the base schema if
     *     called with null.
     */
    @NonNull
    public static AppSearchSchema createMobileApplicationSchemaForPackage(
            @NonNull String packageName) {
        Objects.requireNonNull(packageName);
        AppSearchSchema.Builder schemaBuilder =
                new AppSearchSchema.Builder(getSchemaNameForPackage(packageName))
                        // It's possible the user knows the package name, or wants to search for all
                        // apps from a certain developer. They could search for "com.developer.*".
                        .addProperty(
                                new AppSearchSchema.StringPropertyConfig.Builder(
                                                APP_PROPERTY_PACKAGE_NAME)
                                        .setCardinality(
                                                AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                                        .setIndexingType(
                                                AppSearchSchema.StringPropertyConfig
                                                        .INDEXING_TYPE_PREFIXES)
                                        .setTokenizerType(
                                                AppSearchSchema.StringPropertyConfig
                                                        .TOKENIZER_TYPE_VERBATIM)
                                        .build())
                        .addProperty(
                                new AppSearchSchema.StringPropertyConfig.Builder(
                                                APP_PROPERTY_DISPLAY_NAME)
                                        .setCardinality(
                                                AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                                        .setIndexingType(
                                                AppSearchSchema.StringPropertyConfig
                                                        .INDEXING_TYPE_PREFIXES)
                                        .setTokenizerType(
                                                AppSearchSchema.StringPropertyConfig
                                                        .TOKENIZER_TYPE_PLAIN)
                                        .build())
                        .addProperty(
                                new AppSearchSchema.StringPropertyConfig.Builder(
                                                APP_PROPERTY_ALTERNATE_NAMES)
                                        .setCardinality(
                                                AppSearchSchema.PropertyConfig.CARDINALITY_REPEATED)
                                        .setIndexingType(
                                                AppSearchSchema.StringPropertyConfig
                                                        .INDEXING_TYPE_PREFIXES)
                                        .setTokenizerType(
                                                AppSearchSchema.StringPropertyConfig
                                                        .TOKENIZER_TYPE_PLAIN)
                                        .build())
                        .addProperty(
                                new AppSearchSchema.StringPropertyConfig.Builder(
                                                APP_PROPERTY_ICON_URI)
                                        .setCardinality(
                                                AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                                        .build())
                        .addProperty(
                                new AppSearchSchema.BytesPropertyConfig.Builder(
                                                DEPRECATED_APP_PROPERTY_SHA256_CERTIFICATE)
                                        .setCardinality(
                                                AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                                        .build())
                        .addProperty(
                                new AppSearchSchema.BytesPropertyConfig.Builder(
                                                APP_PROPERTY_SHA256_CERTIFICATES_CURRENT)
                                        .setCardinality(
                                                AppSearchSchema.PropertyConfig.CARDINALITY_REPEATED)
                                        .build())
                        .addProperty(
                                new AppSearchSchema.LongPropertyConfig.Builder(
                                                APP_PROPERTY_UPDATED_TIMESTAMP)
                                        .setIndexingType(
                                                AppSearchSchema.LongPropertyConfig
                                                        .INDEXING_TYPE_RANGE)
                                        .setCardinality(
                                                AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                                        .build())
                        .addProperty(
                                new AppSearchSchema.StringPropertyConfig.Builder(
                                                APP_PROPERTY_CLASS_NAME)
                                        .setCardinality(
                                                AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                                        .build())
                        .addProperty(
                                new AppSearchSchema.BooleanPropertyConfig.Builder(
                                                APP_PROPERTY_IS_APP_FUNCTION_SERVICE_ENABLED)
                                        .setCardinality(
                                                AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                                        .build());

        if (isHandlingMultipleAppFunctionXmlEnabled()) {
            schemaBuilder.addProperty(
                    new AppSearchSchema.DocumentPropertyConfig.Builder(
                                    APP_PROPERTY_APP_FUNCTION_SERVICE_STATES,
                                    AppFunctionServiceState.SCHEMA_TYPE)
                            .setCardinality(AppSearchSchema.PropertyConfig.CARDINALITY_REPEATED)
                            .build());
        }

        return schemaBuilder.build();
    }

    /** Constructs a {@link MobileApplication}. */
    public MobileApplication(@NonNull GenericDocument document) {
        super(document);
    }

    /**
     * Returns the package name this {@link MobileApplication} represents. For example,
     * "com.android.vending".
     */
    @NonNull
    public String getPackageName() {
        return getId();
    }

    /**
     * Returns the display name of the app. This is indexed. This is what is displayed in the
     * launcher. This might look like "Play Store".
     */
    @Nullable
    public String getDisplayName() {
        return getPropertyString(APP_PROPERTY_DISPLAY_NAME);
    }

    /**
     * Returns alternative names of the application. These are indexed. For example, you might have
     * the alternative name "pay" for a wallet app.
     */
    @Nullable
    public String[] getAlternateNames() {
        return getPropertyStringArray(APP_PROPERTY_ALTERNATE_NAMES);
    }

    /**
     * Returns the full name of the resource identifier of the app icon, which can be used for
     * displaying results. The Uri could be
     * "android.resource://com.example.vending/drawable/2131230871", for example.
     */
    @Nullable
    public Uri getIconUri() {
        String uriStr = getPropertyString(APP_PROPERTY_ICON_URI);
        if (uriStr == null) {
            return null;
        }
        try {
            return Uri.parse(uriStr);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Returns the SHA-256 certificate of the application. If the property value is not present, an
     * empty byte array will be returned.
     *
     * @deprecated Use {@link #getSha256CertificatesCurrent()} instead.
     */
    @Deprecated
    @NonNull
    public byte[] getSha256Certificate() {
        byte[] cert = getPropertyBytes(DEPRECATED_APP_PROPERTY_SHA256_CERTIFICATE);
        return cert != null ? cert : new byte[0];
    }

    /**
     * Returns all current SHA-256 certificates of the application. For a single-signer, this will
     * be the most recent certificate. For multi-signer apps, it will be multiple current
     * certificates.
     */
    @NonNull
    public byte[][] getSha256CertificatesCurrent() {
        byte[][] certificates = getPropertyBytesArray(APP_PROPERTY_SHA256_CERTIFICATES_CURRENT);
        return certificates != null ? certificates : new byte[0][];
    }

    /** Returns the last time the app was installed or updated on the device. */
    @CurrentTimeMillisLong
    public long getUpdatedTimestamp() {
        return getPropertyLong(APP_PROPERTY_UPDATED_TIMESTAMP);
    }

    /**
     * Returns the fully qualified name of the Application class for this mobile app. This would
     * look something like "com.android.vending.SearchActivity". Combined with the package name, a
     * launch intent can be created with <code>
     *     Intent launcher = new Intent(Intent.ACTION_MAIN);
     *     launcher.setComponent(new ComponentName(app.getPackageName(), app.getClassName()));
     *     launcher.setPackage(app.getPackageName());
     *     launcher.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
     *     launcher.addCategory(Intent.CATEGORY_LAUNCHER);
     *     appListFragment.getActivity().startActivity(launcher);
     *  </code>
     */
    @Nullable
    public String getClassName() {
        return getPropertyString(APP_PROPERTY_CLASS_NAME);
    }

    /**
     * Returns whether AppFunctionService was effectively enabled when the app was last indexed.
     *
     * <p>For a service to be enabled it needs to be defined in the Manifest and not marked {@code
     * android:enabled="false"}
     */
    public boolean isAppFunctionServiceEnabled() {
        return getPropertyBoolean(APP_PROPERTY_IS_APP_FUNCTION_SERVICE_ENABLED);
    }

    /** Returns the AppFunctionServiceStates for the app. */
    @Nullable
    public AppFunctionServiceState[] getAppFunctionServiceStates() {
        GenericDocument[] documents =
                getPropertyDocumentArray(APP_PROPERTY_APP_FUNCTION_SERVICE_STATES);
        if (documents == null) {
            return null;
        }
        AppFunctionServiceState[] appFunctionServiceStates =
                new AppFunctionServiceState[documents.length];
        for (int i = 0; i < documents.length; i++) {
            appFunctionServiceStates[i] = new AppFunctionServiceState(documents[i]);
        }
        return appFunctionServiceStates;
    }

    /** Builder for {@link MobileApplication}. */
    public static final class Builder extends GenericDocument.Builder<Builder> {
        /**
         * Creates a {@link Builder} with the package name and single certificate.
         *
         * <p>Populates both the legacy {@link #DEPRECATED_APP_PROPERTY_SHA256_CERTIFICATE} and the
         * new {@link #APP_PROPERTY_SHA256_CERTIFICATES_CURRENT} with {@code sha256Certificate} for
         * backward compatibility with existing tests and callers.
         *
         * @param packageName Name of the package.
         * @param sha256Certificate SHA-256 certificate digest of the package (history[0]).
         * @deprecated Use {@link #Builder(String, byte[], byte[][])} to explicitly provide both
         *     the oldest lineage certificate and all current active certificates.
         */
        @Deprecated
        public Builder(@NonNull String packageName, @NonNull byte[] sha256Certificate) {
            this(packageName, sha256Certificate, new byte[][] {sha256Certificate});
        }

        /**
         * Creates a {@link Builder} with the package name, legacy certificate (optional), and
         * current active certificate(s).
         *
         * <p>For single-signer applications (including those with certificate rotation), {@code
         * sha256Certificate} should be the oldest certificate in the signing history (history[0])
         * to maintain backward compatibility for existing persisted schema queries, and {@code
         * sha256CertificatesCurrent} should contain the current active signing certificate
         * (history[last]).
         *
         * <p>For multi-signer applications (e.g. WebAPKs/PWAs), {@code sha256Certificate} should be
         * {@code null}, and {@code sha256CertificatesCurrent} should contain all active co-signing
         * certificates.
         *
         * @param packageName Name of the package.
         * @param sha256Certificate Oldest SHA-256 certificate in history (history[0]) for
         *     single-signer apps, or {@code null} for multi-signer apps.
         * @param sha256CertificatesCurrent All current active SHA-256 certificate digests
         *     (history[last] for single-signers, or all active co-signers for multi-signers).
         */
        public Builder(
                @NonNull String packageName,
                @Nullable byte[] sha256Certificate,
                @NonNull byte[][] sha256CertificatesCurrent) {
            // Changing the schema type dynamically so that we can use separate schemas
            super(
                    APPS_NAMESPACE,
                    Objects.requireNonNull(packageName),
                    getSchemaNameForPackage(packageName));
            setPropertyString(APP_PROPERTY_PACKAGE_NAME, packageName);
            if (sha256Certificate != null) {
                setPropertyBytes(DEPRECATED_APP_PROPERTY_SHA256_CERTIFICATE, sha256Certificate);
            }
            setPropertyBytes(
                    APP_PROPERTY_SHA256_CERTIFICATES_CURRENT,
                    Objects.requireNonNull(sha256CertificatesCurrent));
        }

        /** Sets the current active certificates (can be multiple for multi-signers). */
        @NonNull
        public Builder setSha256CertificatesCurrent(@NonNull byte[]... sha256CertificatesCurrent) {
            setPropertyBytes(
                    APP_PROPERTY_SHA256_CERTIFICATES_CURRENT,
                    Objects.requireNonNull(sha256CertificatesCurrent));
            return this;
        }

        /** Sets the display name. */
        @NonNull
        public Builder setDisplayName(@NonNull String displayName) {
            setPropertyString(APP_PROPERTY_DISPLAY_NAME, Objects.requireNonNull(displayName));
            return this;
        }

        /** Sets the alternate names. An empty array will erase the list. */
        @NonNull
        public Builder setAlternateNames(@NonNull String... alternateNames) {
            setPropertyString(APP_PROPERTY_ALTERNATE_NAMES, Objects.requireNonNull(alternateNames));
            return this;
        }

        /** Sets the icon uri. */
        @NonNull
        public Builder setIconUri(@NonNull String iconUri) {
            setPropertyString(APP_PROPERTY_ICON_URI, Objects.requireNonNull(iconUri));
            return this;
        }

        @NonNull
        public Builder setUpdatedTimestampMs(@CurrentTimeMillisLong long updatedTimestampMs) {
            setPropertyLong(APP_PROPERTY_UPDATED_TIMESTAMP, updatedTimestampMs);
            return this;
        }

        /** Sets the class name. */
        @NonNull
        public Builder setClassName(@NonNull String className) {
            setPropertyString(APP_PROPERTY_CLASS_NAME, Objects.requireNonNull(className));
            return this;
        }

        /**
         * Sets whether the AppFunctionService is effectively enabled in the app.
         *
         * <p>For a service to be enabled it needs to be defined in the Manifest and not marked
         * {@code android:enabled="false"}
         */
        @NonNull
        public Builder setIsAppFunctionServiceEnabled(boolean isAppFunctionServiceEnabled) {
            setPropertyBoolean(
                    APP_PROPERTY_IS_APP_FUNCTION_SERVICE_ENABLED, isAppFunctionServiceEnabled);
            return this;
        }

        /** Sets the {@link AppFunctionServiceState}s for the app function services in the app. */
        @NonNull
        public Builder setAppFunctionServiceStates(
                @NonNull AppFunctionServiceState... appFunctionServiceStates) {
            setPropertyDocument(APP_PROPERTY_APP_FUNCTION_SERVICE_STATES, appFunctionServiceStates);
            return this;
        }

        @NonNull
        public MobileApplication build() {
            return new MobileApplication(super.build());
        }
    }
}
