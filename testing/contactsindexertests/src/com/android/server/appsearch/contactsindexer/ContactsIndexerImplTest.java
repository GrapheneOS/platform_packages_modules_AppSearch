/*
 * Copyright (C) 2022 The Android Open Source Project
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

package com.android.server.appsearch.contactsindexer;

import static com.google.common.truth.Truth.assertThat;

import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import android.annotation.NonNull;
import android.app.appsearch.AppSearchAccount;
import android.app.appsearch.AppSearchManager;
import android.app.appsearch.AppSearchSessionShim;
import android.app.appsearch.SetSchemaRequest;
import android.app.appsearch.flags.Flags;
import android.app.appsearch.testutil.AppSearchSessionShimImpl;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.platform.test.annotations.RequiresFlagsEnabled;
import android.provider.ContactsContract;
import android.test.mock.MockContentResolver;
import android.util.Pair;

import androidx.test.core.app.ApplicationProvider;

import com.android.server.appsearch.contactsindexer.ContactsIndexerImpl.ContactsBatcher;
import com.android.server.appsearch.contactsindexer.appsearchtypes.Person;

import com.google.common.collect.ImmutableList;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;

public class ContactsIndexerImplTest extends FakeContactsProviderTestBase {
    // TODO(b/203605504) we could just use AppSearchHelper.
    private FakeAppSearchHelper mAppSearchHelper;
    private ContactsUpdateStats mUpdateStats;

    @Override
    @Before
    public void setUp() throws Exception {
        super.setUp();
        mAppSearchHelper = new FakeAppSearchHelper(mContext);
        mUpdateStats = new ContactsUpdateStats();
    }

    @Override
    @After
    public void tearDown() throws Exception {
        // Wipe the data in AppSearchHelper.DATABASE_NAME.
        AppSearchManager.SearchContext searchContext =
                new AppSearchManager.SearchContext.Builder(AppSearchHelper.DATABASE_NAME).build();
        AppSearchSessionShim db = AppSearchSessionShimImpl.createSearchSessionAsync(
                searchContext).get();
        SetSchemaRequest setSchemaRequest = new SetSchemaRequest.Builder()
                .setForceOverride(true).build();
        db.setSchemaAsync(setSchemaRequest).get();
        super.tearDown();
    }

    /**
     * Helper method to run a delta update in the test.
     *
     * <p> Get is called on the futures to make this helper method synchronous.
     *
     * @param lastUpdatedTimestamp used as the "since" filter for updating the contacts.
     * @param lastDeletedTimestamp used as the "since" filter for deleting the contacts.
     * @return new (lastUpdatedTimestamp, lastDeletedTimestamp) pair after the update and deletion.
     */
    private Pair<Long, Long> runDeltaUpdateOnContactsIndexerImpl(
            @NonNull ContactsIndexerImpl indexerImpl,
            long lastUpdatedTimestamp,
            long lastDeletedTimestamp,
            @NonNull ContactsUpdateStats updateStats)
            throws ExecutionException, InterruptedException {
        Objects.requireNonNull(indexerImpl);
        Objects.requireNonNull(updateStats);
        List<String> wantedContactIds = new ArrayList<>();
        List<String> unWantedContactIds = new ArrayList<>();

        lastUpdatedTimestamp = ContactsProviderUtil.getUpdatedContactIds(mContext,
                lastUpdatedTimestamp, ContactsProviderUtil.UPDATE_LIMIT_NONE,
                wantedContactIds, /*stats=*/ null);
        lastDeletedTimestamp = ContactsProviderUtil.getDeletedContactIds(mContext,
                lastDeletedTimestamp, unWantedContactIds, /*stats=*/ null);
        indexerImpl.updatePersonCorpusAsync(wantedContactIds, unWantedContactIds,
                updateStats, /*shouldKeepUpdatingOnError=*/ true).get();

        return new Pair<>(lastUpdatedTimestamp, lastDeletedTimestamp);
    }

    @Test
    public void testBatcher_noFlushBeforeReachingLimit() throws Exception {
        int batchSize = 5;
        ContactsBatcher batcher = new ContactsBatcher(mAppSearchHelper, batchSize,
                /*shouldKeepUpdatingOnError=*/ true);

        for (int i = 0; i < batchSize - 1; ++i) {
            batcher.add(new PersonBuilderHelper(/*id=*/ String.valueOf(i),
                            new Person.Builder("namespace", /*id=*/ String.valueOf(i), /*name=*/
                                    String.valueOf(i))).setCreationTimestampMillis(0),
                    mUpdateStats);
        }
        batcher.getCompositeFuture().get();

        assertThat(mAppSearchHelper.mIndexedContacts).isEmpty();
    }

    @Test
    public void testBatcher_autoFlush() throws Exception {
        int batchSize = 5;
        ContactsBatcher batcher = new ContactsBatcher(mAppSearchHelper, batchSize,
                /*shouldKeepUpdatingOnError=*/ true);

        for (int i = 0; i < batchSize; ++i) {
            batcher.add(
                    new PersonBuilderHelper(
                            /*id=*/ String.valueOf(i),
                            new Person.Builder("namespace", /*id=*/ String.valueOf(i), /*name=*/
                                    String.valueOf(i))
                    ).setCreationTimestampMillis(0), mUpdateStats);
        }
        batcher.getCompositeFuture().get();

        assertThat(mAppSearchHelper.mIndexedContacts).hasSize(batchSize);
        assertThat(batcher.getPendingDiffContactsCount()).isEqualTo(0);
        assertThat(batcher.getPendingIndexContactsCount()).isEqualTo(0);
    }

    @Test
    public void testBatcher_contactFingerprintSame_notIndexed() throws Exception {
        int batchSize = 2;
        ContactsBatcher batcher = new ContactsBatcher(mAppSearchHelper, batchSize,
                /*shouldKeepUpdatingOnError=*/ true);
        PersonBuilderHelper builderHelper1 = new PersonBuilderHelper("id1",
                new Person.Builder("namespace", "id1", "name1")
                        .setGivenName("given1")
        ).setCreationTimestampMillis(0);
        PersonBuilderHelper builderHelper2 = new PersonBuilderHelper("id2",
                new Person.Builder("namespace", "id2", "name2")
                        .setGivenName("given2")
        ).setCreationTimestampMillis(0);
        mAppSearchHelper.setExistingContacts(ImmutableList.of(builderHelper1.buildPerson(),
                builderHelper2.buildPerson()));

        // Try to add the same contacts
        batcher.add(builderHelper1, mUpdateStats);
        batcher.add(builderHelper2, mUpdateStats);
        batcher.getCompositeFuture().get();

        assertThat(mAppSearchHelper.mIndexedContacts).isEmpty();
        assertThat(batcher.getPendingDiffContactsCount()).isEqualTo(0);
        assertThat(batcher.getPendingIndexContactsCount()).isEqualTo(0);
    }

    @Test
    public void testBatcher_contactFingerprintDifferent_notIndexedButBatched() throws Exception {
        int batchSize = 2;
        ContactsBatcher batcher = new ContactsBatcher(mAppSearchHelper, batchSize,
                /*shouldKeepUpdatingOnError=*/ true);
        PersonBuilderHelper builderHelper1 = new PersonBuilderHelper("id1",
                new Person.Builder("namespace", "id1", "name1")
                        .setGivenName("given1")
        ).setCreationTimestampMillis(0);
        PersonBuilderHelper builderHelper2 = new PersonBuilderHelper("id2",
                new Person.Builder("namespace", "id2", "name2")
                        .setGivenName("given2")
        ).setCreationTimestampMillis(0);
        mAppSearchHelper.setExistingContacts(
                ImmutableList.of(builderHelper1.buildPerson(), builderHelper2.buildPerson()));

        PersonBuilderHelper sameAsContact1 = builderHelper1;
        // use toBuilder once it works. Now it is not found due to @hide and not sure how since
        // the test does depend on framework-appsearch.impl.
        PersonBuilderHelper notSameAsContact2 = new PersonBuilderHelper("id2",
                new Person.Builder("namespace", "id2", "name2").setGivenName(
                        "given2diff")
        ).setCreationTimestampMillis(0);
        batcher.add(sameAsContact1, mUpdateStats);
        batcher.add(notSameAsContact2, mUpdateStats);
        batcher.getCompositeFuture().get();

        assertThat(mAppSearchHelper.mIndexedContacts).isEmpty();
        assertThat(batcher.getPendingDiffContactsCount()).isEqualTo(0);
        assertThat(batcher.getPendingIndexContactsCount()).isEqualTo(1);
    }

    @Test
    public void testBatcher_contactFingerprintDifferent_Indexed() throws Exception {
        int batchSize = 2;
        ContactsBatcher batcher = new ContactsBatcher(mAppSearchHelper, batchSize,
                /*shouldKeepUpdatingOnError=*/ true);
        PersonBuilderHelper contact1 = new PersonBuilderHelper("id1",
                new Person.Builder("namespace", "id1", "name1")
                        .setGivenName("given1")
        ).setCreationTimestampMillis(0);
        PersonBuilderHelper contact2 = new PersonBuilderHelper("id2",
                new Person.Builder("namespace", "id2", "name2")
                        .setGivenName("given2")
        ).setCreationTimestampMillis(0);
        PersonBuilderHelper contact3 = new PersonBuilderHelper("id3",
                new Person.Builder("namespace", "id3", "name3")
                        .setGivenName("given3")
        ).setCreationTimestampMillis(0);
        mAppSearchHelper.setExistingContacts(
                ImmutableList.of(contact1.buildPerson(), contact2.buildPerson(),
                        contact3.buildPerson()));

        PersonBuilderHelper sameAsContact1 = contact1;
        // use toBuilder once it works. Now it is not found due to @hide and not sure how since
        // the test does depend on framework-appsearch.impl.
        PersonBuilderHelper notSameAsContact2 = new PersonBuilderHelper("id2",
                new Person.Builder("namespace", "id2", "name2").setGivenName(
                        "given2diff")
        ).setCreationTimestampMillis(0);
        PersonBuilderHelper notSameAsContact3 = new PersonBuilderHelper("id3",
                new Person.Builder("namespace", "id3", "name3").setGivenName(
                        "given3diff")
        ).setCreationTimestampMillis(0);
        batcher.add(sameAsContact1, mUpdateStats);
        batcher.add(notSameAsContact2, mUpdateStats);
        batcher.add(notSameAsContact3, mUpdateStats);
        batcher.getCompositeFuture().get();

        assertThat(mAppSearchHelper.mIndexedContacts).isEmpty();
        assertThat(batcher.getPendingDiffContactsCount()).isEqualTo(1);
        assertThat(batcher.getPendingIndexContactsCount()).isEqualTo(1);

        batcher.flushAsync(mUpdateStats).get();

        assertThat(mAppSearchHelper.mIndexedContacts).containsExactly(
                notSameAsContact2.buildPerson(),
                notSameAsContact3.buildPerson());
        assertThat(batcher.getPendingDiffContactsCount()).isEqualTo(0);
        assertThat(batcher.getPendingIndexContactsCount()).isEqualTo(0);
    }

    @Test
    public void testBatcher_contactFingerprintDifferent_IndexedWithOriginalCreationTimestamp()
            throws Exception {
        int batchSize = 2;
        long originalTs = System.currentTimeMillis();
        ContactsBatcher batcher = new ContactsBatcher(mAppSearchHelper, batchSize,
                /*shouldKeepUpdatingOnError=*/ true);
        PersonBuilderHelper contact1 = new PersonBuilderHelper("id1",
                new Person.Builder("namespace", "id1", "name1")
                        .setGivenName("given1")
        ).setCreationTimestampMillis(originalTs);
        PersonBuilderHelper contact2 = new PersonBuilderHelper("id2",
                new Person.Builder("namespace", "id2", "name2")
                        .setGivenName("given2")
        ).setCreationTimestampMillis(originalTs);
        PersonBuilderHelper contact3 = new PersonBuilderHelper("id3",
                new Person.Builder("namespace", "id3", "name3")
                        .setGivenName("given3")
        ).setCreationTimestampMillis(originalTs);
        mAppSearchHelper.setExistingContacts(
                ImmutableList.of(contact1.buildPerson(), contact2.buildPerson(),
                        contact3.buildPerson()));
        long updatedTs1 = originalTs + 1;
        long updatedTs2 = originalTs + 2;
        long updatedTs3 = originalTs + 3;
        PersonBuilderHelper sameAsContact1 = new PersonBuilderHelper("id1",
                new Person.Builder("namespace", "id1", "name1")
                        .setGivenName("given1")
        ).setCreationTimestampMillis(updatedTs1);
        // use toBuilder once it works. Now it is not found due to @hide and not sure how since
        // the test does depend on framework-appsearch.impl.
        PersonBuilderHelper notSameAsContact2 = new PersonBuilderHelper("id2",
                new Person.Builder("namespace", "id2", "name2").setGivenName(
                        "given2diff")
        ).setCreationTimestampMillis(updatedTs2);
        PersonBuilderHelper notSameAsContact3 = new PersonBuilderHelper("id3",
                new Person.Builder("namespace", "id3", "name3").setGivenName(
                        "given3diff")
        ).setCreationTimestampMillis(updatedTs3);

        assertThat(sameAsContact1.buildPerson().getCreationTimestampMillis()).isEqualTo(updatedTs1);
        assertThat(notSameAsContact2.buildPerson().getCreationTimestampMillis()).isEqualTo(
                updatedTs2);
        assertThat(notSameAsContact3.buildPerson().getCreationTimestampMillis()).isEqualTo(
                updatedTs3);

        batcher.add(sameAsContact1, mUpdateStats);
        batcher.add(notSameAsContact2, mUpdateStats);
        batcher.add(notSameAsContact3, mUpdateStats);
        batcher.flushAsync(mUpdateStats).get();

        assertThat(mAppSearchHelper.mIndexedContacts).hasSize(2);
        assertThat(mAppSearchHelper.mExistingContacts.get(
                "id1").getGivenName()).isEqualTo("given1");
        assertThat(mAppSearchHelper.mExistingContacts.get(
                "id2").getGivenName()).isEqualTo("given2diff");
        assertThat(mAppSearchHelper.mExistingContacts.get(
                "id3").getGivenName()).isEqualTo("given3diff");
        // But the timestamps remain same.
        assertThat(mAppSearchHelper.mExistingContacts.get(
                "id1").getCreationTimestampMillis()).isEqualTo(originalTs);
        assertThat(mAppSearchHelper.mExistingContacts.get(
                "id2").getCreationTimestampMillis()).isEqualTo(originalTs);
        assertThat(mAppSearchHelper.mExistingContacts.get(
                "id3").getCreationTimestampMillis()).isEqualTo(originalTs);
    }

    @Test
    public void testBatcher_contactNew_notIndexedButBatched() throws Exception {
        int batchSize = 2;
        ContactsBatcher batcher = new ContactsBatcher(mAppSearchHelper, batchSize,
                /*shouldKeepUpdatingOnError=*/ true);
        PersonBuilderHelper contact1 = new PersonBuilderHelper("id1",
                new Person.Builder("namespace", "id1", "name1")
                        .setGivenName("given1")
        ).setCreationTimestampMillis(0);
        mAppSearchHelper.setExistingContacts(ImmutableList.of(contact1.buildPerson()));

        PersonBuilderHelper sameAsContact1 = contact1;
        // use toBuilder once it works. Now it is not found due to @hide and not sure how since
        // the test does depend on framework-appsearch.impl.
        PersonBuilderHelper newContact = new PersonBuilderHelper("id2",
                new Person.Builder("namespace", "id2", "name2").setGivenName(
                        "given2diff")
        ).setCreationTimestampMillis(0);
        batcher.add(sameAsContact1, mUpdateStats);
        batcher.add(newContact, mUpdateStats);
        batcher.getCompositeFuture().get();

        assertThat(mAppSearchHelper.mIndexedContacts).isEmpty();
        assertThat(batcher.getPendingDiffContactsCount()).isEqualTo(0);
        assertThat(batcher.getPendingIndexContactsCount()).isEqualTo(1);
    }

    @Test
    public void testBatcher_contactNew_indexed() throws Exception {
        int batchSize = 2;
        ContactsBatcher batcher = new ContactsBatcher(mAppSearchHelper, batchSize,
                /*shouldKeepUpdatingOnError=*/ true);
        PersonBuilderHelper contact1 = new PersonBuilderHelper("id1",
                new Person.Builder("namespace", "id1", "name1")
                        .setGivenName("given1")).setCreationTimestampMillis(0);
        mAppSearchHelper.setExistingContacts(ImmutableList.of(contact1.buildPerson()));

        PersonBuilderHelper sameAsContact1 = contact1;
        // use toBuilder once it works. Now it is not found due to @hide and not sure how since
        // the test does depend on framework-appsearch.impl.
        PersonBuilderHelper newContact1 = new PersonBuilderHelper("id2",
                new Person.Builder("namespace", "id2", "name2").setGivenName(
                        "given2diff")
        ).setCreationTimestampMillis(0);
        PersonBuilderHelper newContact2 = new PersonBuilderHelper("id3",
                new Person.Builder("namespace", "id3", "name3").setGivenName(
                        "given3diff")
        ).setCreationTimestampMillis(0);
        batcher.add(sameAsContact1, mUpdateStats);
        batcher.add(newContact1, mUpdateStats);
        batcher.add(newContact2, mUpdateStats);
        batcher.getCompositeFuture().get();

        assertThat(mAppSearchHelper.mIndexedContacts).isEmpty();
        assertThat(batcher.getPendingDiffContactsCount()).isEqualTo(1);
        assertThat(batcher.getPendingIndexContactsCount()).isEqualTo(1);

        batcher.flushAsync(mUpdateStats).get();

        assertThat(mAppSearchHelper.mIndexedContacts).containsExactly(newContact1.buildPerson(),
                newContact2.buildPerson());
        assertThat(batcher.getPendingDiffContactsCount()).isEqualTo(0);
        assertThat(batcher.getPendingIndexContactsCount()).isEqualTo(0);
    }

    @Test
    public void testBatcher_batchedContactClearedAfterFlush() throws Exception {
        int batchSize = 5;
        ContactsBatcher batcher = new ContactsBatcher(mAppSearchHelper, batchSize,
                /*shouldKeepUpdatingOnError=*/ true);

        // First batch
        for (int i = 0; i < batchSize; ++i) {
            batcher.add(new PersonBuilderHelper(/*id=*/ String.valueOf(i),
                    new Person.Builder("namespace", /*id=*/ String.valueOf(i), /*name=*/
                            String.valueOf(i))
            ).setCreationTimestampMillis(0), mUpdateStats);
        }
        batcher.getCompositeFuture().get();

        assertThat(mAppSearchHelper.mIndexedContacts).hasSize(batchSize);
        assertThat(batcher.getPendingDiffContactsCount()).isEqualTo(0);
        assertThat(batcher.getPendingIndexContactsCount()).isEqualTo(0);


        mAppSearchHelper.mIndexedContacts.clear();
        // Second batch. Make sure the first batch has been cleared.
        for (int i = 0; i < batchSize; ++i) {
            batcher.add(new PersonBuilderHelper(/*id=*/ String.valueOf(i),
                    new Person.Builder("namespace", /*id=*/ String.valueOf(i), /*name=*/
                            String.valueOf(i))
                            // Different from previous ones to bypass the fingerprinting.
                            .addNote("note")
            ).setCreationTimestampMillis(0), mUpdateStats);
        }
        batcher.getCompositeFuture().get();

        assertThat(mAppSearchHelper.mIndexedContacts).hasSize(batchSize);
        assertThat(batcher.getPendingDiffContactsCount()).isEqualTo(0);
        assertThat(batcher.getPendingIndexContactsCount()).isEqualTo(0);
    }

    private MatrixCursor makeCursorWithSpecificColumns(String[] columns, ContentValues[] rows) {
        MatrixCursor cursor = new MatrixCursor(columns);
        for (ContentValues row : rows) {
            Object[] rowData = new Object[columns.length];
            for (int i = 0; i < columns.length; i++) {
                rowData[i] = row.get(columns[i]);
            }
            cursor.addRow(rowData);
        }
        return cursor;
    }

    @Test
    @RequiresFlagsEnabled({Flags.FLAG_ENABLE_CONTACTS_INDEXER_EXTENDED_PROPERTIES,
            Flags.FLAG_ENABLE_SCHEMAS_WIPEOUT_ACCOUNT_PROPERTY_PATHS})
    public void testContactsIndexerImpl_indexContactsFromCursor_checkAccountFields()
            throws Exception {
        ContactsIndexerImpl contactsIndexerImpl = new ContactsIndexerImpl(mContext,
                mAppSearchHelper);

        // 1. Insert a contact into CP2
        ContentValues dummyValues = new ContentValues();
        mContext.getContentResolver().insert(ContactsContract.Contacts.CONTENT_URI, dummyValues);

        // 2. Insert account info into raw_contacts table
        long contactId = 0; // First contact in FakeContactsProvider has ID 0
        ContentValues rawContactValues = new ContentValues();
        rawContactValues.put(ContactsContract.RawContacts.CONTACT_ID, contactId);
        rawContactValues.put(ContactsContract.RawContacts.ACCOUNT_NAME, "test_account_name");
        rawContactValues.put(ContactsContract.RawContacts.ACCOUNT_TYPE, "test_account_type");
        mContext.getContentResolver().insert(ContactsContract.RawContacts.CONTENT_URI,
                rawContactValues);

        // 3. Index contacts
        List<String> wantedIds = ImmutableList.of(String.valueOf(contactId));
        contactsIndexerImpl.updatePersonCorpusAsync(wantedIds, /*unWantedIds=*/ ImmutableList.of(),
                mUpdateStats, /*shouldKeepUpdatingOnError=*/ true).get();

        // 4. Verify indexed contact has account info
        assertThat(mAppSearchHelper.mIndexedContacts).hasSize(1);
        Person person = mAppSearchHelper.mIndexedContacts.get(0);
        assertThat(person.getAccounts()).hasLength(1);
        AppSearchAccount account = person.getAccounts()[0];
        assertThat(account.getAccountName()).isEqualTo("test_account_name");
        assertThat(account.getAccountType()).isEqualTo("test_account_type");
    }

    @Test
    @RequiresFlagsEnabled({Flags.FLAG_ENABLE_CONTACTS_INDEXER_EXTENDED_PROPERTIES,
            Flags.FLAG_ENABLE_SCHEMAS_WIPEOUT_ACCOUNT_PROPERTY_PATHS})
    public void testContactsIndexerImpl_indexMultipleContacts_checkMultipleAccounts()
            throws Exception {
        ContactsIndexerImpl contactsIndexerImpl = new ContactsIndexerImpl(mContext,
                mAppSearchHelper);

        // Insert 2 contacts
        mContext.getContentResolver().insert(ContactsContract.Contacts.CONTENT_URI,
                new ContentValues());
        mContext.getContentResolver().insert(ContactsContract.Contacts.CONTENT_URI,
                new ContentValues());

        // Insert account info for contact 0 (2 accounts)
        ContentValues account1 = new ContentValues();
        account1.put(ContactsContract.RawContacts.CONTACT_ID, 0);
        account1.put(ContactsContract.RawContacts.ACCOUNT_NAME, "acc0_1_name");
        account1.put(ContactsContract.RawContacts.ACCOUNT_TYPE, "acc0_1_type");
        mContext.getContentResolver().insert(ContactsContract.RawContacts.CONTENT_URI, account1);

        ContentValues account2 = new ContentValues();
        account2.put(ContactsContract.RawContacts.CONTACT_ID, 0);
        account2.put(ContactsContract.RawContacts.ACCOUNT_NAME, "acc0_2_name");
        account2.put(ContactsContract.RawContacts.ACCOUNT_TYPE, "acc0_2_type");
        mContext.getContentResolver().insert(ContactsContract.RawContacts.CONTENT_URI, account2);

        // Insert account info for contact 1 (1 account)
        ContentValues account3 = new ContentValues();
        account3.put(ContactsContract.RawContacts.CONTACT_ID, 1);
        account3.put(ContactsContract.RawContacts.ACCOUNT_NAME, "acc1_1_name");
        account3.put(ContactsContract.RawContacts.ACCOUNT_TYPE, "acc1_1_type");
        mContext.getContentResolver().insert(ContactsContract.RawContacts.CONTENT_URI, account3);

        // Index contacts
        List<String> wantedIds = ImmutableList.of("0", "1");
        contactsIndexerImpl.updatePersonCorpusAsync(wantedIds, /*unWantedIds=*/ ImmutableList.of(),
                mUpdateStats, /*shouldKeepUpdatingOnError=*/ true).get();

        // Verify indexed contacts
        assertThat(mAppSearchHelper.mIndexedContacts).hasSize(2);

        // Contact 0
        Person person0 = mAppSearchHelper.mIndexedContacts.get(0);
        assertThat(person0.getId()).isEqualTo("0");
        assertThat(person0.getAccounts()).hasLength(2);
        assertThat(person0.getAccounts()[0].getAccountName()).isEqualTo("acc0_1_name");
        assertThat(person0.getAccounts()[0].getAccountType()).isEqualTo("acc0_1_type");
        assertThat(person0.getAccounts()[1].getAccountName()).isEqualTo("acc0_2_name");
        assertThat(person0.getAccounts()[1].getAccountType()).isEqualTo("acc0_2_type");

        // Contact 1
        Person person1 = mAppSearchHelper.mIndexedContacts.get(1);
        assertThat(person1.getId()).isEqualTo("1");
        assertThat(person1.getAccounts()).hasLength(1);
        assertThat(person1.getAccounts()[0].getAccountName()).isEqualTo("acc1_1_name");
        assertThat(person1.getAccounts()[0].getAccountType()).isEqualTo("acc1_1_type");
    }

    @Test
    @RequiresFlagsEnabled({Flags.FLAG_ENABLE_CONTACTS_INDEXER_EXTENDED_PROPERTIES,
            Flags.FLAG_ENABLE_SCHEMAS_WIPEOUT_ACCOUNT_PROPERTY_PATHS})
    public void testBatchUpdateContacts_multipleBatches_allAccountsPopulated() throws Exception {
        ContactsIndexerImpl contactsIndexerImpl = new ContactsIndexerImpl(mContext,
                mAppSearchHelper);

        // Prepare 2 batches worth of contacts containing account information
        int totalNum = 2 * ContactsIndexerImpl.NUM_CONTACTS_PER_BATCH_FOR_CP2;
        List<String> wantedIds = new ArrayList<>(totalNum);
        ContentResolver resolver = mContext.getContentResolver();
        ContentValues dummyValues = new ContentValues();

        for (int i = 0; i < totalNum; i++) {
            // Insert the aggregate contact
            resolver.insert(ContactsContract.Contacts.CONTENT_URI, dummyValues);
            long contactId = i;
            wantedIds.add(String.valueOf(contactId));

            ContentValues rawContactValues = new ContentValues();
            rawContactValues.put(ContactsContract.RawContacts.CONTACT_ID, contactId);
            rawContactValues.put(ContactsContract.RawContacts.ACCOUNT_NAME, "account_name_" + i);
            rawContactValues.put(ContactsContract.RawContacts.ACCOUNT_TYPE, "account_type_" + i);
            resolver.insert(ContactsContract.RawContacts.CONTENT_URI, rawContactValues);
        }

        contactsIndexerImpl.batchUpdateContactsAsync(
                wantedIds,
                mUpdateStats,
                /*shouldKeepUpdatingOnError=*/ true).get();

        assertThat(mAppSearchHelper.mIndexedContacts).hasSize(totalNum);

        // Verify that all contacts have account info populated
        for (int i = 0; i < totalNum; i++) {
            // Find the indexed person by ID to ensure we are checking the right one
            final String currentId = String.valueOf(i);
            Person person = mAppSearchHelper.mIndexedContacts.stream()
                    .filter(p -> p.getId().equals(currentId))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Contact " + currentId + " not found"));

            // Verify account info exists and is correct
            assertThat(person.getAccounts()).hasLength(1);
            AppSearchAccount account = person.getAccounts()[0];
            assertThat(account.getAccountName()).isEqualTo("account_name_" + i);
            assertThat(account.getAccountType()).isEqualTo("account_type_" + i);
        }
    }

    @Test
    public void testContactsIndexerImpl_indexContactsFromCursor_checkMetadataFields()
            throws Exception {
        ContactsIndexerImpl contactsIndexerImpl = new ContactsIndexerImpl(mContext,
                mAppSearchHelper);
        ContactsBatcher contactsBatcher = new ContactsBatcher(mAppSearchHelper,
                /*batchSize=*/ 1,
                /*shouldKeepUpdatingOnError=*/ true);

        String[] columns = new String[]{
                ContactsContract.Data.CONTACT_ID,
                ContactsContract.Data.DISPLAY_NAME_PRIMARY,
                ContactsContract.Data.STARRED,
                ContactsContract.Data.PINNED,
                ContactsContract.Data.CUSTOM_RINGTONE,
                ContactsContract.Data.SEND_TO_VOICEMAIL,
                ContactsContract.Data.MIMETYPE,
                ContactsContract.Data.DATA1
        };

        ContentValues value1 = new ContentValues();
        long contactId = 123L;
        String name = "John Doe";
        int pinned = 2;
        value1.put(ContactsContract.Data.CONTACT_ID, contactId);
        value1.put(ContactsContract.Data.DISPLAY_NAME_PRIMARY, "John Doe");
        value1.put(ContactsContract.Data.STARRED, 1);
        value1.put(ContactsContract.Data.PINNED, 2);
        value1.put(ContactsContract.Data.CUSTOM_RINGTONE, "content://ringtone/123");
        value1.put(ContactsContract.Data.SEND_TO_VOICEMAIL, 1);

        // VIP custom Mimetype row
        ContentValues value2 = new ContentValues();
        value2.put(ContactsContract.Data.CONTACT_ID, contactId);
        value2.put(ContactsContract.Data.MIMETYPE, ContactsIndexerImpl.VIP_MIMETYPE);
        value2.put(ContactsContract.Data.DATA1, 1);

        Cursor cursor = makeCursorWithSpecificColumns(columns, new ContentValues[]{value1, value2});
        contactsIndexerImpl.indexContactsFromCursorAsync(cursor, mUpdateStats, contactsBatcher,
                        /*shouldKeepUpdatingOnError=*/ true)
                .get();

        assertThat(mAppSearchHelper.mIndexedContacts).hasSize(1);
        Person person = mAppSearchHelper.mIndexedContacts.getFirst();
        assertThat(person.getId()).isEqualTo(String.valueOf(contactId));
        assertThat(person.getName()).isEqualTo(name);
        assertThat(person.isImportant()).isTrue();

        if (Flags.enableContactsIndexerExtendedProperties()) {
            assertThat(person.getPinnedPosition()).isEqualTo(pinned);
            assertThat(person.hasCustomRingtone()).isTrue();
            assertThat(person.isVip()).isTrue();
        }
    }

    @Test
    public void testContactsIndexerImpl_batchRemoveContacts_largerThanBatchSize() throws Exception {
        ContactsIndexerImpl contactsIndexerImpl = new ContactsIndexerImpl(mContext,
                mAppSearchHelper);
        int totalNum = ContactsIndexerImpl.NUM_DELETED_CONTACTS_PER_BATCH_FOR_APPSEARCH + 1;
        List<String> removedIds = new ArrayList<>(totalNum);
        for (int i = 0; i < totalNum; ++i) {
            removedIds.add(String.valueOf(i));
        }

        contactsIndexerImpl.batchRemoveContactsAsync(removedIds,
                mUpdateStats, /*shouldKeepUpdatingOnError=*/ true).get();

        assertThat(mAppSearchHelper.mRemovedIds).hasSize(removedIds.size());
        assertThat(mAppSearchHelper.mRemovedIds).isEqualTo(removedIds);
    }

    @Test
    public void testContactsIndexerImpl_batchRemoveContacts_smallerThanBatchSize()
            throws Exception {
        ContactsIndexerImpl contactsIndexerImpl = new ContactsIndexerImpl(mContext,
                mAppSearchHelper);
        int totalNum = ContactsIndexerImpl.NUM_DELETED_CONTACTS_PER_BATCH_FOR_APPSEARCH - 1;
        List<String> removedIds = new ArrayList<>(totalNum);
        for (int i = 0; i < totalNum; ++i) {
            removedIds.add(String.valueOf(i));
        }

        contactsIndexerImpl.batchRemoveContactsAsync(removedIds,
                mUpdateStats, /*shouldKeepUpdatingOnError=*/ true).get();

        assertThat(mAppSearchHelper.mRemovedIds).hasSize(removedIds.size());
        assertThat(mAppSearchHelper.mRemovedIds).isEqualTo(removedIds);
    }

    @Test
    public void testContactsIndexerImpl_batchUpdateContactsNullCursor_shouldContinueOnError()
            throws Exception {
        MockContentResolver spyContentResolver = spy(mMockContentResolver);
        doCallRealMethod()
                .doReturn(null)
                .doCallRealMethod()
                .when(spyContentResolver)
                .query(/* uri = */eq(ContactsContract.Data.CONTENT_URI), any(), any(), any(),
                        any());
        Context spyContext = new ContextWrapper(ApplicationProvider.getApplicationContext()) {
            @Override
            public ContentResolver getContentResolver() {
                return spyContentResolver;
            }
        };
        ContactsIndexerImpl contactsIndexerImpl = new ContactsIndexerImpl(spyContext,
                mAppSearchHelper);

        // Insert contacts
        ContentResolver resolver = mContext.getContentResolver();
        ContentValues dummyValues = new ContentValues();
        int totalNum = 3 * ContactsIndexerImpl.NUM_CONTACTS_PER_BATCH_FOR_CP2;
        for (int i = 0; i < totalNum; i++) {
            resolver.insert(ContactsContract.Contacts.CONTENT_URI, dummyValues);
        }

        // Index three batches of contacts
        List<String> wantedIds = new ArrayList<>(totalNum);
        for (int i = 0; i < totalNum; ++i) {
            wantedIds.add(String.valueOf(i));
        }
        contactsIndexerImpl.batchUpdateContactsAsync(wantedIds,
                mUpdateStats, /*shouldKeepUpdatingOnError=*/ true).get();

        // Contacts indexer should have failed on the second batch but continued to the third batch
        List<String> ids = new ArrayList<>(
                2 * ContactsIndexerImpl.NUM_CONTACTS_PER_BATCH_FOR_CP2);
        for (int i = 0; i < ContactsIndexerImpl.NUM_CONTACTS_PER_BATCH_FOR_CP2; ++i) {
            ids.add(String.valueOf(i));
        }
        for (int i = 2 * ContactsIndexerImpl.NUM_CONTACTS_PER_BATCH_FOR_CP2; i < totalNum; ++i) {
            ids.add(String.valueOf(i));
        }
        List<String> indexedIds = mAppSearchHelper.mIndexedContacts.stream().map(
                Person::getId).collect(Collectors.toList());
        assertThat(indexedIds).isEqualTo(ids);
        verify(spyContentResolver, times(3))
                .query(/* uri = */eq(ContactsContract.Data.CONTENT_URI), any(), any(), any(),
                        any());
        if (Flags.enableContactsIndexerExtendedProperties()
                && Flags.enableSchemasWipeoutAccountPropertyPaths()) {
            // ContactsIndexer sends a separate query per batch to the RawContacts table when
            // this is enabled
            verify(spyContentResolver, times(2))
                    .query(/* uri =*/eq(ContactsContract.RawContacts.CONTENT_URI), any(), any(),
                            any(), any());
        }
    }

    @Test
    public void testContactsIndexerImpl_batchUpdateContactsNullCursor_shouldNotContinueOnError() {
        MockContentResolver spyContentResolver = spy(mMockContentResolver);
        doCallRealMethod()
                .doReturn(null)
                .doCallRealMethod()
                .when(spyContentResolver).query(/* uri =*/eq(ContactsContract.Data.CONTENT_URI),
                        any(), any(), any(), any());
        Context spyContext = new ContextWrapper(ApplicationProvider.getApplicationContext()) {
            @Override
            public ContentResolver getContentResolver() {
                return spyContentResolver;
            }
        };
        ContactsIndexerImpl contactsIndexerImpl = new ContactsIndexerImpl(spyContext,
                mAppSearchHelper);

        // Insert contacts
        ContentResolver resolver = mContext.getContentResolver();
        ContentValues dummyValues = new ContentValues();
        int totalNum = 3 * ContactsIndexerImpl.NUM_CONTACTS_PER_BATCH_FOR_CP2;
        for (int i = 0; i < totalNum; i++) {
            resolver.insert(ContactsContract.Contacts.CONTENT_URI, dummyValues);
        }

        // Index three batches of contacts
        List<String> wantedIds = new ArrayList<>(totalNum);
        for (int i = 0; i < totalNum; ++i) {
            wantedIds.add(String.valueOf(i));
        }
        CompletableFuture<Void> future = contactsIndexerImpl.batchUpdateContactsAsync(wantedIds,
                mUpdateStats, /*shouldKeepUpdatingOnError=*/ false);
        ExecutionException thrown = assertThrows(ExecutionException.class, future::get);
        assertThat(thrown).hasMessageThat().contains(
                "Cursor was returned as null while querying CP2.");

        // Contacts indexer should have stopped indexing on/before the second batch
        assertThat(mAppSearchHelper.mIndexedContacts.size()).isAtMost(
                ContactsIndexerImpl.NUM_CONTACTS_PER_BATCH_FOR_CP2);
        verify(spyContentResolver, times(2))
                .query(/* uri =*/eq(ContactsContract.Data.CONTENT_URI), any(), any(), any(), any());
        if (Flags.enableContactsIndexerExtendedProperties()
                && Flags.enableSchemasWipeoutAccountPropertyPaths()) {
            // ContactsIndexer sends a separate query per batch to the RawContacts table when
            // this is enabled
            verify(spyContentResolver, times(1))
                    .query(/* uri =*/eq(ContactsContract.RawContacts.CONTENT_URI), any(), any(),
                            any(), any());
        }
    }

    @Test
    public void testContactsIndexerImpl_batchUpdateContactsThrows_shouldContinueOnError()
            throws Exception {
        MockContentResolver spyContentResolver = spy(mMockContentResolver);
        doCallRealMethod()
                .doThrow(new RuntimeException("mock exception"))
                .doCallRealMethod()
                .when(spyContentResolver)
                .query(/* uri =*/eq(ContactsContract.Data.CONTENT_URI), any(), any(), any(), any());
        Context spyContext = new ContextWrapper(ApplicationProvider.getApplicationContext()) {
            @Override
            public ContentResolver getContentResolver() {
                return spyContentResolver;
            }
        };
        ContactsIndexerImpl contactsIndexerImpl = new ContactsIndexerImpl(spyContext,
                mAppSearchHelper);

        // Insert contacts
        ContentResolver resolver = mContext.getContentResolver();
        ContentValues dummyValues = new ContentValues();
        int totalNum = 3 * ContactsIndexerImpl.NUM_CONTACTS_PER_BATCH_FOR_CP2;
        for (int i = 0; i < totalNum; i++) {
            resolver.insert(ContactsContract.Contacts.CONTENT_URI, dummyValues);
        }

        // Index three batches of contacts
        List<String> wantedIds = new ArrayList<>(totalNum);
        for (int i = 0; i < totalNum; ++i) {
            wantedIds.add(String.valueOf(i));
        }
        contactsIndexerImpl.batchUpdateContactsAsync(wantedIds,
                mUpdateStats, /*/*shouldKeepUpdatingOnError=*/ true).get();

        // Contacts indexer should have failed on the second batch but continued to the third batch
        List<String> ids = new ArrayList<>(
                2 * ContactsIndexerImpl.NUM_CONTACTS_PER_BATCH_FOR_CP2);
        for (int i = 0; i < ContactsIndexerImpl.NUM_CONTACTS_PER_BATCH_FOR_CP2; ++i) {
            ids.add(String.valueOf(i));
        }
        for (int i = 2 * ContactsIndexerImpl.NUM_CONTACTS_PER_BATCH_FOR_CP2; i < totalNum; ++i) {
            ids.add(String.valueOf(i));
        }
        List<String> indexedIds = mAppSearchHelper.mIndexedContacts.stream().map(
                Person::getId).collect(Collectors.toList());
        assertThat(indexedIds).isEqualTo(ids);
        verify(spyContentResolver, times(3))
                .query(/* uri =*/eq(ContactsContract.Data.CONTENT_URI), any(), any(), any(), any());
        if (Flags.enableContactsIndexerExtendedProperties()
                && Flags.enableSchemasWipeoutAccountPropertyPaths()) {
            // ContactsIndexer sends a separate query per batch to the RawContacts table when
            // this is enabled
            verify(spyContentResolver, times(2))
                    .query(/* uri =*/eq(ContactsContract.RawContacts.CONTENT_URI), any(), any(),
                            any(), any());
        }
    }

    @Test
    public void testContactsIndexerImpl_batchUpdateContactsThrows_shouldNotContinueOnError() {
        MockContentResolver spyContentResolver = spy(mMockContentResolver);
        doCallRealMethod()
                .doThrow(new RuntimeException("mock exception"))
                .doCallRealMethod()
                .when(spyContentResolver)
                .query(/* uri =*/eq(ContactsContract.Data.CONTENT_URI), any(), any(), any(), any());
        Context spyContext = new ContextWrapper(ApplicationProvider.getApplicationContext()) {
            @Override
            public ContentResolver getContentResolver() {
                return spyContentResolver;
            }
        };
        ContactsIndexerImpl contactsIndexerImpl = new ContactsIndexerImpl(spyContext,
                mAppSearchHelper);

        // Insert contacts
        ContentResolver resolver = mContext.getContentResolver();
        ContentValues dummyValues = new ContentValues();
        int totalNum = 3 * ContactsIndexerImpl.NUM_CONTACTS_PER_BATCH_FOR_CP2;
        for (int i = 0; i < totalNum; i++) {
            resolver.insert(ContactsContract.Contacts.CONTENT_URI, dummyValues);
        }

        // Index three batches of contacts
        List<String> wantedIds = new ArrayList<>(totalNum);
        for (int i = 0; i < totalNum; ++i) {
            wantedIds.add(String.valueOf(i));
        }
        CompletableFuture<Void> future = contactsIndexerImpl.batchUpdateContactsAsync(wantedIds,
                mUpdateStats, /*shouldKeepUpdatingOnError=*/ false);
        ExecutionException thrown = assertThrows(ExecutionException.class, future::get);
        assertThat(thrown).hasMessageThat().contains("mock exception");

        // Contacts indexer should have stopped indexing on/before the second batch
        assertThat(mAppSearchHelper.mIndexedContacts.size()).isAtMost(
                ContactsIndexerImpl.NUM_CONTACTS_PER_BATCH_FOR_CP2);
        verify(spyContentResolver, times(2))
                .query(/* uri =*/eq(ContactsContract.Data.CONTENT_URI), any(), any(), any(), any());
        if (Flags.enableContactsIndexerExtendedProperties()
                && Flags.enableSchemasWipeoutAccountPropertyPaths()) {
            // ContactsIndexer sends a separate query per batch to the RawContacts table when
            // this is enabled
            verify(spyContentResolver, times(1))
                    .query(/* uri =*/eq(ContactsContract.RawContacts.CONTENT_URI), any(), any(),
                            any(), any());
        }
    }
}
