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

import static android.app.appsearch.testutil.FrameworkFlagUtils.isFlagEnabled;

import static com.google.common.truth.Truth.assertThat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import android.Manifest;
import android.annotation.CurrentTimeMillisLong;
import android.annotation.NonNull;
import android.annotation.SuppressLint;
import android.app.appsearch.AppSearchManager;
import android.app.appsearch.AppSearchSchema;
import android.app.appsearch.AppSearchSessionShim;
import android.app.appsearch.GenericDocument;
import android.app.appsearch.GlobalSearchSessionShim;
import android.app.appsearch.PackageIdentifier;
import android.app.appsearch.SearchResult;
import android.app.appsearch.SearchResultsShim;
import android.app.appsearch.SearchSpec;
import android.app.appsearch.SetSchemaRequest;
import android.app.appsearch.SetSchemaResponse;
import android.app.appsearch.testutil.AppSearchSessionShimImpl;
import android.app.appsearch.testutil.GlobalSearchSessionShimImpl;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.content.res.Resources;

import com.android.server.appsearch.appsindexer.appsearchtypes.AppFunctionStaticMetadata;
import com.android.server.appsearch.appsindexer.appsearchtypes.AppOpenEvent;
import com.android.server.appsearch.appsindexer.appsearchtypes.MobileApplication;

import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;

class TestUtils {
    // In the mocking tests, integers are appended to this prefix to create unique package names.
    public static final String FAKE_PACKAGE_PREFIX = "com.fake.package";
    public static final Signature FAKE_SIGNATURE = new Signature("deadbeef");

    // Represents a schema compatible with MobileApplication. This is used to test compatible schema
    // upgrades. It is compatible as changing to MobileApplication just adds properties.
    public static final AppSearchSchema COMPATIBLE_APP_SCHEMA =
            new AppSearchSchema.Builder(MobileApplication.SCHEMA_TYPE)
                    .addProperty(
                            new AppSearchSchema.StringPropertyConfig.Builder(
                                            MobileApplication.APP_PROPERTY_PACKAGE_NAME)
                                    .setCardinality(
                                            AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                                    .setIndexingType(
                                            AppSearchSchema.StringPropertyConfig
                                                    .INDEXING_TYPE_PREFIXES)
                                    .setTokenizerType(
                                            AppSearchSchema.StringPropertyConfig
                                                    .TOKENIZER_TYPE_VERBATIM)
                                    .build())
                    .build();

    // Represents a schema compatible with AppOpenEvent. This is used to test compatible schema
    // upgrades. It is compatible as changing to AppOpenEvent just adds properties.
    public static final AppSearchSchema COMPATIBLE_APP_OPEN_EVENT_SCHEMA =
            new AppSearchSchema.Builder(AppOpenEvent.SCHEMA_TYPE)
                    .addProperty(
                            new AppSearchSchema.StringPropertyConfig.Builder(
                                            MobileApplication.APP_PROPERTY_PACKAGE_NAME)
                                    .setCardinality(
                                            AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                                    .setIndexingType(
                                            AppSearchSchema.StringPropertyConfig
                                                    .INDEXING_TYPE_PREFIXES)
                                    .setTokenizerType(
                                            AppSearchSchema.StringPropertyConfig
                                                    .TOKENIZER_TYPE_VERBATIM)
                                    .build())
                    .build();

    // Represents a schema incompatible with MobileApplication. This is used to test incompatible
    // schema upgrades. It is incompatible as changing to MobileApplication removes the
    // "NotPackageName" field.
    public static final AppSearchSchema INCOMPATIBLE_APP_SCHEMA =
            new AppSearchSchema.Builder(MobileApplication.SCHEMA_TYPE)
                    .addProperty(
                            new AppSearchSchema.StringPropertyConfig.Builder("NotPackageName")
                                    .setCardinality(
                                            AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                                    .setIndexingType(
                                            AppSearchSchema.StringPropertyConfig
                                                    .INDEXING_TYPE_PREFIXES)
                                    .setTokenizerType(
                                            AppSearchSchema.StringPropertyConfig
                                                    .TOKENIZER_TYPE_PLAIN)
                                    .build())
                    .build();

    // Represents a schema incompatible with AppOpenEvent. This is used to test incompatible schema
    // upgrades. It is incompatible as changing to AppOpenEvent will remove the "NotPackageName"
    // field.
    public static final AppSearchSchema INCOMPATIBLE_APP_OPEN_EVENT_SCHEMA =
            new AppSearchSchema.Builder(AppOpenEvent.SCHEMA_TYPE)
                    .addProperty(
                            new AppSearchSchema.StringPropertyConfig.Builder(
                                            "NotPackageName") // Different field name
                                    .setCardinality(
                                            AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                                    .setIndexingType(
                                            AppSearchSchema.StringPropertyConfig
                                                    .INDEXING_TYPE_PREFIXES)
                                    .setTokenizerType(
                                            AppSearchSchema.StringPropertyConfig
                                                    .TOKENIZER_TYPE_VERBATIM)
                                    .build())
                    .build();

    /**
     * Represents all properties of {@link AppFunctionStaticMetadata#PARENT_TYPE_APPSEARCH_SCHEMA}
     * in XSD format understandable by {@link AppFunctionSchemaParser}.
     */
    public static final String APP_FUNCTION_STATIC_METADATA_PARENT_PROPERTIES =
            "        <xs:element name=\"functionId\" type=\"xs:string\" cardinality=\""
                    + AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL
                    + "\" indexingType=\""
                    + AppSearchSchema.StringPropertyConfig.INDEXING_TYPE_EXACT_TERMS
                    + "\" tokenizerType=\""
                    + AppSearchSchema.StringPropertyConfig.TOKENIZER_TYPE_VERBATIM
                    + "\" />\n"
                    + "        <xs:element name=\"packageName\" type=\"xs:string\" cardinality=\""
                    + AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL
                    + "\" indexingType=\""
                    + AppSearchSchema.StringPropertyConfig.INDEXING_TYPE_EXACT_TERMS
                    + "\" tokenizerType=\""
                    + AppSearchSchema.StringPropertyConfig.TOKENIZER_TYPE_VERBATIM
                    + "\" />\n"
                    + "        <xs:element name=\"schemaName\" type=\"xs:string\" cardinality=\""
                    + AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL
                    + "\" indexingType=\""
                    + AppSearchSchema.StringPropertyConfig.INDEXING_TYPE_EXACT_TERMS
                    + "\" tokenizerType=\""
                    + AppSearchSchema.StringPropertyConfig.TOKENIZER_TYPE_VERBATIM
                    + "\" />\n"
                    + "        <xs:element name=\"schemaVersion\" type=\"xs:long\" cardinality=\""
                    + AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL
                    + "\" indexingType=\""
                    + AppSearchSchema.LongPropertyConfig.INDEXING_TYPE_RANGE
                    + "\" />\n"
                    + "        <xs:element name=\"schemaCategory\" type=\"xs:string\" "
                    + "cardinality=\""
                    + AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL
                    + "\" indexingType=\""
                    + AppSearchSchema.StringPropertyConfig.INDEXING_TYPE_EXACT_TERMS
                    + "\" tokenizerType=\""
                    + AppSearchSchema.StringPropertyConfig.TOKENIZER_TYPE_VERBATIM
                    + "\" />\n"
                    + "        <xs:element name=\"enabledByDefault\" type=\"xs:boolean\" "
                    + "cardinality=\""
                    + AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL
                    + "\" />\n"
                    + "        <xs:element name=\"restrictCallersWithExecuteAppFunctions\" type=\""
                    + "xs:boolean\" cardinality=\""
                    + AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL
                    + "\" />\n"
                    + "        <xs:element name=\"displayNameStringRes\" type=\"xs:long\" "
                    + "cardinality=\""
                    + AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL
                    + "\" />\n"
                    + "        <xs:element name=\"mobileApplicationQualifiedId\" type=\"xs:string"
                    + "\" cardinality=\""
                    + AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL
                    + "\" joinableValueType=\""
                    + AppSearchSchema.StringPropertyConfig.JOINABLE_VALUE_TYPE_QUALIFIED_ID
                    + "\" />\n";

    /**
     * Represents {@link AppFunctionStaticMetadata#PARENT_TYPE_APPSEARCH_SCHEMA} in XSD format
     * understandable by {@link AppFunctionSchemaParser}.
     */
    public static final String APP_FUNCTION_STATIC_METADATA_PARENT_SCHEMA_XSD =
            "<xs:schema xmlns:xs=\"http://www.w3.org/2001/XMLSchema\">"
                    + "    <xs:documentType name=\"AppFunctionStaticMetadata\">"
                    + APP_FUNCTION_STATIC_METADATA_PARENT_PROPERTIES
                    + "    </xs:documentType>"
                    + "</xs:schema>";

    /** Test appfunctions XML with print function. */
    public static final String APP_FUNCTION_XML_WITH_PRINT =
            "<?xml version=\"1.0\" encoding=\"utf-8\" standalone=\"yes\"?>\n"
                    + "<appfunctions>\n"
                    + "  <AppFunctionStaticMetadata>\n"
                    + "    <id>com.appLevelSchema.utils#print</id>\n"
                    + "    <functionId>com.appLevelSchema.utils#print</functionId>\n"
                    + "    <scope>global</scope>\n"
                    + "  </AppFunctionStaticMetadata>\n"
                    + "</appfunctions>";

    /** Test appfunctions XML with search function. */
    public static final String APP_FUNCTION_XML_WITH_SEARCH =
            "<?xml version=\"1.0\" encoding=\"utf-8\" standalone=\"yes\"?>\n"
                    + "<appfunctions>\n"
                    + "  <AppFunctionStaticMetadata>\n"
                    + "    <id>com.appLevelSchema.utils#search</id>\n"
                    + "    <functionId>com.appLevelSchema.utils#search</functionId>\n"
                    + "    <scope>global</scope>\n"
                    + "  </AppFunctionStaticMetadata>\n"
                    + "</appfunctions>";

    /**
     * Creates a fake {@link PackageInfo} object.
     *
     * @param variant provides variation in the mocked PackageInfo so we can index multiple fake
     *     apps.
     */
    @NonNull
    public static PackageInfo createFakePackageInfo(int variant) {
        String pkgName = FAKE_PACKAGE_PREFIX + variant;
        PackageInfo packageInfo = new PackageInfo();
        packageInfo.packageName = pkgName;
        packageInfo.versionName = "10.0.0";
        packageInfo.lastUpdateTime = variant;
        SigningInfo signingInfo = Mockito.mock(SigningInfo.class);
        when(signingInfo.getSigningCertificateHistory())
                .thenReturn(new Signature[] {FAKE_SIGNATURE});
        packageInfo.signingInfo = signingInfo;

        ApplicationInfo appInfo = new ApplicationInfo();
        appInfo.packageName = pkgName;
        appInfo.className = pkgName + ".FakeActivity";
        appInfo.name = "package" + variant;
        appInfo.versionCode = 10;
        packageInfo.applicationInfo = appInfo;

        return packageInfo;
    }

    /** Creates a fake {@link PackageInfo} with multiple signing certificates. */
    @NonNull
    public static PackageInfo createFakePackageInfoWithMultipleCertificates(
            int variant, Signature[] signatures) {
        String pkgName = FAKE_PACKAGE_PREFIX + variant;
        PackageInfo packageInfo = new PackageInfo();
        packageInfo.packageName = pkgName;
        packageInfo.versionName = "10.0.0";
        packageInfo.lastUpdateTime = variant;
        SigningInfo signingInfo = Mockito.mock(SigningInfo.class);
        when(signingInfo.hasMultipleSigners()).thenReturn(signatures.length > 1);
        when(signingInfo.getApkContentsSigners()).thenReturn(signatures);
        when(signingInfo.getSigningCertificateHistory()).thenReturn(signatures);
        packageInfo.signingInfo = signingInfo;

        ApplicationInfo appInfo = new ApplicationInfo();
        appInfo.packageName = pkgName;
        appInfo.className = pkgName + ".FakeActivity";
        appInfo.name = "package" + variant;
        appInfo.versionCode = 10;
        packageInfo.applicationInfo = appInfo;

        return packageInfo;
    }

    /**
     * Creates multiple fake {@link PackageInfo} objects
     *
     * @param numApps number of PackageInfos to create.
     * @see #createFakePackageInfo
     */
    @NonNull
    public static List<PackageInfo> createFakePackageInfos(int numApps) {
        List<PackageInfo> packageInfoList = new ArrayList<>();
        for (int i = 0; i < numApps; i++) {
            packageInfoList.add(createFakePackageInfo(i));
        }
        return packageInfoList;
    }

    /**
     * Generates a mock launch activity resolve info corresponding to the same package created by
     * {@link #createFakePackageInfo} with the same variant.
     *
     * @param variant adds variation in the mocked ResolveInfo so we can index multiple fake apps.
     */
    @NonNull
    public static ResolveInfo createFakeLaunchResolveInfo(int variant) {
        String pkgName = FAKE_PACKAGE_PREFIX + variant;
        ResolveInfo mockResolveInfo = new ResolveInfo();
        mockResolveInfo.activityInfo = new ActivityInfo();
        mockResolveInfo.activityInfo.packageName = pkgName;
        mockResolveInfo.activityInfo.name = pkgName + ".FakeActivity";
        mockResolveInfo.activityInfo.icon = 42;

        mockResolveInfo.activityInfo.applicationInfo = new ApplicationInfo();
        mockResolveInfo.activityInfo.applicationInfo.packageName = pkgName;
        mockResolveInfo.activityInfo.applicationInfo.name = "Fake Application Name"; // Optional
        mockResolveInfo.activityInfo.applicationInfo.nonLocalizedLabel = "Fake Application Name";
        return mockResolveInfo;
    }

    /**
     * Generates a mock app function activity resolve info corresponding to the same package created
     * by {@link #createFakePackageInfo} with the same variant.
     *
     * @param variant adds variation in the mocked ResolveInfo so we can index multiple fake apps.
     */
    @NonNull
    @SuppressLint(
            // Manifest.permission.BIND_APP_FUNCTION_SERVICE is only available on API 36+. But it's
            // just a string literal so it should be fine to use.
            "NewApi")
    public static ResolveInfo createFakeAppFunctionResolveInfo(int variant) {
        String pkgName = FAKE_PACKAGE_PREFIX + variant;
        ResolveInfo mockResolveInfo = new ResolveInfo();
        mockResolveInfo.serviceInfo = new ServiceInfo();
        mockResolveInfo.serviceInfo.applicationInfo = new ApplicationInfo();
        mockResolveInfo.serviceInfo.packageName = pkgName;
        mockResolveInfo.serviceInfo.name = pkgName + ".FakeActivity";
        mockResolveInfo.serviceInfo.permission = Manifest.permission.BIND_APP_FUNCTION_SERVICE;

        return mockResolveInfo;
    }

    /**
     * Generates multiple mock ResolveInfos.
     *
     * @see #createFakeLaunchResolveInfo
     * @param numApps number of mock ResolveInfos to create
     */
    @NonNull
    public static List<ResolveInfo> createFakeResolveInfos(int numApps) {
        List<ResolveInfo> resolveInfoList = new ArrayList<>();
        for (int i = 0; i < numApps; i++) {
            resolveInfoList.add(createFakeLaunchResolveInfo(i));
        }
        return resolveInfoList;
    }

    /**
     * Configure a mock {@link PackageManager} to return certain {@link PackageInfo}s and {@link
     * ResolveInfo}s when getInstalledPackages and queryIntentActivities are called, respectively.
     *
     * <p>Note: use Mockito.reset() in case you need to call this method twice for the same mock.
     */
    public static void setupMockPackageManager(
            @NonNull PackageManager pm,
            @NonNull List<PackageInfo> packages,
            @NonNull List<ResolveInfo> activities,
            @NonNull List<ResolveInfo> appFunctionServices)
            throws Exception {
        Objects.requireNonNull(pm);
        Objects.requireNonNull(packages);
        Objects.requireNonNull(activities);
        when(pm.getInstalledPackages(anyInt())).thenReturn(packages);
        Resources res = Mockito.mock(Resources.class);
        when(res.getResourcePackageName(anyInt())).thenReturn("idk");
        when(res.getResourceTypeName(anyInt())).thenReturn("type");
        when(pm.getResourcesForApplication((ApplicationInfo) any())).thenReturn(res);
        when(pm.getApplicationLabel(any())).thenReturn("label");
        when(pm.queryIntentActivities(any(), eq(0))).then(i -> activities);
        when(pm.queryIntentServices(any(), eq(0))).then(i -> appFunctionServices);
        when(pm.getProperty(any(), anyString()))
                .thenThrow(PackageManager.NameNotFoundException.class);
    }

    /**
     * Sets up a mock {@link UsageStatsManager} to return the given {@link UsageEvents} when
     * queryEvents is called.
     */
    public static void setupMockUsageStatsManager(
            @NonNull UsageStatsManager usm, @NonNull UsageEvents usageEvents) throws Exception {
        Objects.requireNonNull(usm);
        Objects.requireNonNull(usageEvents);
        when(usm.queryEvents(anyLong(), anyLong())).thenReturn(usageEvents);
    }

    /** Wipes out the apps database. */
    public static void removeFakePackageDocuments(
            @NonNull Context context, @NonNull ExecutorService executorService)
            throws ExecutionException, InterruptedException {
        Objects.requireNonNull(context);
        Objects.requireNonNull(executorService);

        AppSearchSessionShim db =
                AppSearchSessionShimImpl.createSearchSessionAsync(
                                context,
                                new AppSearchManager.SearchContext.Builder("apps-db").build(),
                                executorService)
                        .get();

        SetSchemaResponse unused =
                db.setSchemaAsync(new SetSchemaRequest.Builder().setForceOverride(true).build())
                        .get();
    }

    /** Wipes out the app open events database. */
    public static void removeFakeAppOpenEventDocuments(
            @NonNull Context context, @NonNull ExecutorService executorService)
            throws ExecutionException, InterruptedException {
        Objects.requireNonNull(context);
        Objects.requireNonNull(executorService);

        AppSearchSessionShim db =
                AppSearchSessionShimImpl.createSearchSessionAsync(
                                context,
                                new AppSearchManager.SearchContext.Builder("app-open-events-db")
                                        .build(),
                                executorService)
                        .get();

        SetSchemaResponse unused =
                db.setSchemaAsync(new SetSchemaRequest.Builder().setForceOverride(true).build())
                        .get();
    }

    /**
     * Search for documents indexed by the Apps Indexer. The database, namespace, and schematype are
     * all configured.
     *
     * @param pageSize The page size to use in the {@link SearchSpec}. By setting to a expected
     *     amount + 1, you can verify that the expected quantity of apps docs are present.
     */
    @NonNull
    public static List<SearchResult> searchAppSearchForApps(int pageSize)
            throws ExecutionException, InterruptedException {
        GlobalSearchSessionShim globalSession =
                GlobalSearchSessionShimImpl.createGlobalSearchSessionAsync().get();
        SearchSpec allDocumentIdsSpec =
                new SearchSpec.Builder()
                        .addFilterNamespaces(MobileApplication.APPS_NAMESPACE)
                        // We don't want to search over real indexed apps here, just the ones in the
                        // test
                        .addFilterPackageNames("com.android.appsearch.appsindexertests")
                        .addProjection(
                                SearchSpec.SCHEMA_TYPE_WILDCARD,
                                Collections.singletonList(
                                        MobileApplication.APP_PROPERTY_UPDATED_TIMESTAMP))
                        .setResultCountPerPage(pageSize)
                        .build();
        // Don't want to get this confused with real indexed apps.
        SearchResultsShim results =
                globalSession.search(/* queryExpression= */ "com.fake.package", allDocumentIdsSpec);
        return results.getNextPageAsync().get();
    }

    /**
     * Creates an {@link AppSearchSessionShim} for the same database the apps indexer interacts with
     * for mock packages. This is useful for verifying indexed documents and directly adding
     * documents.
     */
    @NonNull
    public static AppSearchSessionShim createFakeAppIndexerSession(
            @NonNull Context context, @NonNull ExecutorService executorService)
            throws ExecutionException, InterruptedException {
        Objects.requireNonNull(context);
        Objects.requireNonNull(executorService);
        return AppSearchSessionShimImpl.createSearchSessionAsync(
                        context,
                        new AppSearchManager.SearchContext.Builder("apps-db").build(),
                        executorService)
                .get();
    }

    /**
     * Creates an {@link AppSearchSessionShim} for the same database the app open eventss indexer
     * interacts with for mock events.
     */
    @NonNull
    public static AppSearchSessionShim createFakeAppOpenEventsIndexerSession(
            @NonNull Context context, @NonNull ExecutorService executorService)
            throws ExecutionException, InterruptedException {
        Objects.requireNonNull(context);
        Objects.requireNonNull(executorService);
        return AppSearchSessionShimImpl.createSearchSessionAsync(
                        context,
                        new AppSearchManager.SearchContext.Builder("app-open-events-db").build(),
                        executorService)
                .get();
    }

    /**
     * Generates a mock {@link MobileApplication} corresponding to the same package created by
     * {@link #createFakePackageInfo} with the same variant.
     *
     * @param variant adds variation to the MobileApplication document.
     */
    @NonNull
    public static MobileApplication createFakeMobileApplication(int variant) {
        return new MobileApplication.Builder(
                        FAKE_PACKAGE_PREFIX + variant,
                        FAKE_SIGNATURE.toByteArray(),
                        new byte[][] {FAKE_SIGNATURE.toByteArray()})
                .setDisplayName("Fake Application Name")
                .setIconUri("https://cs.android.com")
                .setClassName(".class")
                .setUpdatedTimestampMs(variant)
                .setAlternateNames("Mock")
                .build();
    }

    /**
     * Generates a mock {@link AppOpenEvent} document.
     *
     * @param timestamp the timestamp of the AppOpenEvent document.
     * @return a {@link AppOpenEvent} document with the given timestamp.
     */
    @NonNull
    public static AppOpenEvent createFakeAppOpenEvent(@CurrentTimeMillisLong long timestamp) {
        return AppOpenEvent.create(FAKE_PACKAGE_PREFIX, timestamp);
    }

    /**
     * Generates multiple mock {@link MobileApplication} objects.
     *
     * @see #createFakeMobileApplication
     */
    @NonNull
    public static List<MobileApplication> createMobileApplications(int numApps) {
        List<MobileApplication> appList = new ArrayList<>();
        for (int i = 0; i < numApps; i++) {
            appList.add(createFakeMobileApplication(i));
        }
        return appList;
    }

    /**
     * Generates a mock {@link AppFunctionStaticMetadata} corresponding to the same package created
     * by {@link #createFakePackageInfo} with the same variant.
     *
     * @param packageVariant changes the package of the AppFunctionStaticMetadata document.
     * @param functionVariant changes the function id of the AppFunctionStaticMetadata document.
     */
    @NonNull
    public static AppFunctionStaticMetadata createFakeAppFunction(
            int packageVariant, int functionVariant, Context context) {
        var builder =
                new AppFunctionStaticMetadata.Builder(
                        FAKE_PACKAGE_PREFIX + packageVariant,
                        "function_id" + functionVariant,
                        context.getPackageName());

        if (isFlagEnabled(android.app.appfunctions.flags.Flags.FLAG_ENABLE_DYNAMIC_APP_FUNCTIONS)) {
            builder.setServiceName("TestAppFunctionService").setScope("global");
        }

        return builder.build();
    }

    /**
     * Returns a package identifier representing some mock package.
     *
     * @param variant Provides variety in the package name in the same manner as {@link
     *     #createFakePackageInfo} and {@link #createFakeMobileApplication}
     */
    @NonNull
    public static PackageIdentifier createMockPackageIdentifier(int variant) {
        return new PackageIdentifier(FAKE_PACKAGE_PREFIX + variant, FAKE_SIGNATURE.toByteArray());
    }

    /** Returns multiple package identifiers for use in testing. */
    @NonNull
    public static List<PackageIdentifier> createMockPackageIdentifiers(int numApps) {
        List<PackageIdentifier> packageIdList = new ArrayList<>();
        for (int i = 0; i < numApps; i++) {
            packageIdList.add(createMockPackageIdentifier(i));
        }
        return packageIdList;
    }

    /**
     * Creates a mock {@link UsageEvents} object.
     *
     * @param events the events to add to the UsageEvents object.
     * @return a {@link UsageEvents} object with the given events.
     */
    public static UsageEvents createUsageEvents(UsageEvents.Event... events) {
        return new UsageEvents(Arrays.asList(events), new String[] {});
    }

    /**
     * Creates a mock {@link UsageEvents} object.
     *
     * @param numEvents the number of events to add to the UsageEvents object.
     * @return a {@link UsageEvents} object with the given events.
     */
    public static UsageEvents createManyUsageEvents(int numEvents) {
        List<UsageEvents.Event> events = new ArrayList<>();
        for (int i = 0; i < numEvents; i++) {
            events.add(
                    createIndividualUsageEvent(
                            UsageEvents.Event.ACTIVITY_RESUMED, i, "com.fake.package" + i));
        }
        return new UsageEvents(events, new String[] {});
    }

    /**
     * Creates a mock {@link UsageEvents.Event} object.
     *
     * @param eventType the event type of the UsageEvents.Event object.
     * @param timestamp the timestamp of the UsageEvents.Event object.
     * @param packageName the package name of the UsageEvents.Event object.
     * @return a {@link UsageEvents.Event} object with the given event type, timestamp, and package
     *     name.
     */
    public static UsageEvents.Event createIndividualUsageEvent(
            int eventType, long timestamp, String packageName) {
        UsageEvents.Event e = new UsageEvents.Event();
        e.mEventType = eventType;
        e.mTimeStamp = timestamp;
        e.mPackage = packageName;
        return e;
    }

    /**
     * Asserts that the app function ID is set correctly in the given {@link GenericDocument}.
     *
     * @param appFunction The {@link GenericDocument} representing the app function.
     * @param packageName The package name of the app.
     * @param functionId The ID of the app function.
     */
    public static void assertAppFunctionIdInGenericDocument(
            GenericDocument appFunction, String packageName, String functionId) {
        assertThat(appFunction.getId()).isEqualTo(packageName + "/" + functionId);
        assertThat(appFunction.getPropertyString("functionId")).isEqualTo(functionId);
    }
}
