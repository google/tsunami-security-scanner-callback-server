/*
 * Copyright 2022 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.tsunami.callbackserver.storage;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.truth.Truth.assertThat;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.protobuf.util.Timestamps;
import com.google.tsunami.callbackserver.common.config.InMemoryStorageConfig;
import com.google.tsunami.callbackserver.common.time.testing.FakeUtcClock;
import com.google.tsunami.callbackserver.proto.Interaction;
import com.google.tsunami.callbackserver.storage.InMemoryInteractionStore.TtlCache;
import com.google.tsunami.callbackserver.storage.InteractionStore.InteractionType;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogManager;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;
import java.util.stream.IntStream;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link InteractionStore}. */
@RunWith(JUnit4.class)
public final class InMemoryInteractionStoreTest {
  private static final String FAKE_CBID =
      "b0f3dc043a9c5c05f67651a8c9108b4c2b98e7246b2eea14cb204295";
  private static final Duration TEN_SECONDS = Duration.ofSeconds(10);
  private static final String STORE_LOGGER_NAME = InMemoryInteractionStore.class.getName();

  private final FakeUtcClock fakeUtcClock =
      FakeUtcClock.create().setNow(Instant.parse("2020-01-01T00:00:00.00Z"));

  private InMemoryInteractionStore interactionStore;
  private ConcurrentHashMap<String, ImmutableList<Interaction>> data;
  private TtlCache storageBackend;

  @Before
  public void setup() throws Exception {
    data = new ConcurrentHashMap<>();
    storageBackend = new TtlCache(data, fakeUtcClock, InMemoryStorageConfig.createForTesting());
    interactionStore = new InMemoryInteractionStore(storageBackend);
  }

  @Test
  public void add_httpInteraction_createsNewHttpRecord() {
    interactionStore.add(FAKE_CBID, InteractionType.HTTP_INTERACTION);

    assertThat(data)
        .containsExactly(
            FAKE_CBID,
            ImmutableList.of(
                Interaction.newBuilder()
                    .setIsHttpInteraction(true)
                    .setRecordTime(Timestamps.fromMillis(Instant.now(fakeUtcClock).toEpochMilli()))
                    .build()));
  }

  @Test
  public void add_dnsInteraction_createsNewDnsRecord() {
    interactionStore.add(FAKE_CBID, InteractionType.DNS_INTERACTION);

    assertThat(data)
        .containsExactly(
            FAKE_CBID,
            ImmutableList.of(
                Interaction.newBuilder()
                    .setIsDnsInteraction(true)
                    .setRecordTime(Timestamps.fromMillis(Instant.now(fakeUtcClock).toEpochMilli()))
                    .build()));
  }

  @Test
  public void add_existingLog_appendsInteractionList() {
    Instant timeForFirstLog = fakeUtcClock.instant();
    interactionStore.add(FAKE_CBID, InteractionType.HTTP_INTERACTION);

    fakeUtcClock.advance(Duration.ofSeconds(1));
    Instant timeForSecondLog = fakeUtcClock.instant();
    interactionStore.add(FAKE_CBID, InteractionType.DNS_INTERACTION);

    assertThat(data)
        .containsExactly(
            FAKE_CBID,
            ImmutableList.of(
                Interaction.newBuilder()
                    .setIsHttpInteraction(true)
                    .setRecordTime(Timestamps.fromMillis(timeForFirstLog.toEpochMilli()))
                    .build(),
                Interaction.newBuilder()
                    .setIsDnsInteraction(true)
                    .setRecordTime(Timestamps.fromMillis(timeForSecondLog.toEpochMilli()))
                    .build()));
  }

  @Test
  public void add_existingLogSameInteractionType_appendsInteractionList() {
    Instant timeForFirstLog = fakeUtcClock.instant();
    interactionStore.add(FAKE_CBID, InteractionType.DNS_INTERACTION);

    fakeUtcClock.advance(Duration.ofSeconds(1));
    Instant timeForSecondLog = fakeUtcClock.instant();
    interactionStore.add(FAKE_CBID, InteractionType.DNS_INTERACTION);

    assertThat(data)
        .containsExactly(
            FAKE_CBID,
            ImmutableList.of(
                Interaction.newBuilder()
                    .setIsDnsInteraction(true)
                    .setRecordTime(Timestamps.fromMillis(timeForFirstLog.toEpochMilli()))
                    .build(),
                Interaction.newBuilder()
                    .setIsDnsInteraction(true)
                    .setRecordTime(Timestamps.fromMillis(timeForSecondLog.toEpochMilli()))
                    .build()));
  }

  @Test
  public void get_matchingCbid_returnsAllInteractions() {
    interactionStore.add(FAKE_CBID, InteractionType.HTTP_INTERACTION);

    assertThat(interactionStore.get(FAKE_CBID))
        .containsExactly(
            Interaction.newBuilder()
                .setIsHttpInteraction(true)
                .setRecordTime(Timestamps.fromMillis(Instant.now(fakeUtcClock).toEpochMilli()))
                .build());
  }

  @Test
  public void get_unknownCbid_returnsEmpty() {
    interactionStore.add(FAKE_CBID, InteractionType.HTTP_INTERACTION);

    assertThat(interactionStore.get("RANDOM_CBID")).isEmpty();
  }

  @Test
  public void delete_existingCbid_deletesAllInteractions() {
    interactionStore.add(FAKE_CBID, InteractionType.HTTP_INTERACTION);

    interactionStore.delete(FAKE_CBID);

    assertThat(data).isEmpty();
  }

  @Test
  public void delete_unknownCbid_doesNothing() {
    interactionStore.add(FAKE_CBID, InteractionType.HTTP_INTERACTION);

    interactionStore.delete("RANDOM_CBID");

    assertThat(data)
        .containsExactly(
            FAKE_CBID,
            ImmutableList.of(
                Interaction.newBuilder()
                    .setIsHttpInteraction(true)
                    .setRecordTime(Timestamps.fromMillis(Instant.now(fakeUtcClock).toEpochMilli()))
                    .build()));
  }

  @Test
  public void ttlCacheCleanUp_whenTtlSet_removedExpiredInteractionRecords() {
    // TTL = 10s
    storageBackend =
        new TtlCache(
            data,
            fakeUtcClock,
            InMemoryStorageConfig.fromRawData(
                ImmutableMap.of("interaction_ttl_secs", 10, "cleanup_interval_secs", 10)));
    interactionStore = new InMemoryInteractionStore(storageBackend);

    interactionStore.add("expired_cbid_1", InteractionType.DNS_INTERACTION); // T - 13s

    fakeUtcClock.advance(Duration.ofSeconds(2));
    interactionStore.add("expired_cbid_2", InteractionType.DNS_INTERACTION); // T - 11s

    fakeUtcClock.advance(Duration.ofSeconds(5));
    interactionStore.add("unexpired_cbid_1", InteractionType.DNS_INTERACTION); // T - 6s

    fakeUtcClock.advance(Duration.ofSeconds(6));
    interactionStore.add("unexpired_cbid_2", InteractionType.DNS_INTERACTION); // T

    ImmutableSet<String> cbidBeforeCleanup = ImmutableSet.copyOf(data.keySet());
    storageBackend.cleanup();
    ImmutableSet<String> cbidAfterCleanup = ImmutableSet.copyOf(data.keySet());

    assertThat(cbidBeforeCleanup)
        .containsExactly(
            "expired_cbid_1", "expired_cbid_2", "unexpired_cbid_1", "unexpired_cbid_2");
    assertThat(cbidAfterCleanup).containsExactly("unexpired_cbid_1", "unexpired_cbid_2");
  }

  @Test
  public void ttlCacheCleanUp_whenEarliestInteractionExpired_removedTheEntireCbidRecord() {
    // TTL = 10s
    storageBackend =
        new TtlCache(
            data,
            fakeUtcClock,
            InMemoryStorageConfig.fromRawData(
                ImmutableMap.of("interaction_ttl_secs", 10, "cleanup_interval_secs", 10)));
    interactionStore = new InMemoryInteractionStore(storageBackend);

    interactionStore.add("expired_cbid", InteractionType.DNS_INTERACTION); // T - 13s

    fakeUtcClock.advance(Duration.ofSeconds(2));
    interactionStore.add("expired_cbid", InteractionType.DNS_INTERACTION); // T - 11s

    fakeUtcClock.advance(Duration.ofSeconds(5));
    interactionStore.add("expired_cbid", InteractionType.DNS_INTERACTION); // T - 6s

    fakeUtcClock.advance(Duration.ofSeconds(6));
    interactionStore.add("expired_cbid", InteractionType.DNS_INTERACTION); // T

    ImmutableSet<String> cbidBeforeCleanup = ImmutableSet.copyOf(data.keySet());
    storageBackend.cleanup();
    ImmutableSet<String> cbidAfterCleanup = ImmutableSet.copyOf(data.keySet());

    assertThat(cbidBeforeCleanup).containsExactly("expired_cbid");
    assertThat(cbidAfterCleanup).isEmpty();
  }

  @Test
  public void ttlCacheConstructor_nonPositiveMaxEntries_throwsIllegalArgumentException() {
    assertThrows(IllegalArgumentException.class, () -> newBoundedCache(TEN_SECONDS, 0, 1));
  }

  @Test
  public void
      ttlCacheConstructor_nonPositiveMaxInteractionsPerEntry_throwsIllegalArgumentException() {
    assertThrows(IllegalArgumentException.class, () -> newBoundedCache(TEN_SECONDS, 1, 0));
  }

  @Test
  public void add_defaultLimits_boundsInteractionsPerCbidAndDistinctCbids() {
    for (int i = 0; i < TtlCache.MAX_INTERACTIONS_PER_ENTRY + 5; i++) {
      interactionStore.add(FAKE_CBID, InteractionType.HTTP_INTERACTION);
    }
    for (int i = 0; i < TtlCache.MAX_ENTRIES + 5; i++) {
      interactionStore.add(cbid(i), InteractionType.DNS_INTERACTION);
    }

    assertThat(data).hasSize(TtlCache.MAX_ENTRIES);
    assertThat(interactionStore.get(FAKE_CBID)).hasSize(TtlCache.MAX_INTERACTIONS_PER_ENTRY);
    assertThat(interactionStore.get(cbid(TtlCache.MAX_ENTRIES))).isEmpty();
  }

  @Test
  public void add_newCbidsBeyondMaxEntries_dropsNewCbids() {
    useBoundedCache(TEN_SECONDS, 3, 4);

    for (int i = 0; i < 5; i++) {
      interactionStore.add(cbid(i), InteractionType.HTTP_INTERACTION);
    }

    assertThat(data.keySet()).containsExactly(cbid(0), cbid(1), cbid(2));
    assertThat(interactionStore.get(cbid(3))).isEmpty();
    assertThat(interactionStore.get(cbid(4))).isEmpty();
  }

  @Test
  public void add_existingCbidAtMaxEntries_recordsUpToPerEntryCap() {
    useBoundedCache(TEN_SECONDS, 2, 3);
    interactionStore.add(cbid(0), InteractionType.HTTP_INTERACTION);
    interactionStore.add(cbid(1), InteractionType.HTTP_INTERACTION);

    for (int i = 0; i < 5; i++) {
      interactionStore.add(cbid(0), InteractionType.HTTP_INTERACTION);
    }
    interactionStore.add(cbid(2), InteractionType.HTTP_INTERACTION);

    assertThat(data.keySet()).containsExactly(cbid(0), cbid(1));
    assertThat(interactionStore.get(cbid(0))).hasSize(3);
    assertThat(interactionStore.get(cbid(1))).hasSize(1);
  }

  @Test
  public void add_interactionsBeyondPerEntryCap_retainsEarliestInteractionsUpToCap() {
    useBoundedCache(TEN_SECONDS, 3, 4);
    Instant firstRecordTime = fakeUtcClock.instant();

    for (int i = 0; i < 10; i++) {
      interactionStore.add(FAKE_CBID, InteractionType.DNS_INTERACTION);
      fakeUtcClock.advance(Duration.ofMillis(100));
    }

    ImmutableList<Interaction> interactions = interactionStore.get(FAKE_CBID);
    assertThat(interactions)
        .containsExactly(
            dnsInteractionAt(firstRecordTime),
            dnsInteractionAt(firstRecordTime.plusMillis(100)),
            dnsInteractionAt(firstRecordTime.plusMillis(200)),
            dnsInteractionAt(firstRecordTime.plusMillis(300)))
        .inOrder();
  }

  @Test
  public void add_httpFloodAtPerEntryCap_stillRecordsOneDnsInteraction() {
    useBoundedCache(TEN_SECONDS, 3, 4);
    Instant firstRecordTime = fakeUtcClock.instant();
    for (int i = 0; i < 10; i++) {
      interactionStore.add(FAKE_CBID, InteractionType.HTTP_INTERACTION);
    }

    fakeUtcClock.advance(Duration.ofSeconds(1));
    Instant dnsRecordTime = fakeUtcClock.instant();
    interactionStore.add(FAKE_CBID, InteractionType.DNS_INTERACTION);
    interactionStore.add(FAKE_CBID, InteractionType.DNS_INTERACTION);
    interactionStore.add(FAKE_CBID, InteractionType.HTTP_INTERACTION);

    assertThat(interactionStore.get(FAKE_CBID))
        .containsExactly(
            httpInteractionAt(firstRecordTime),
            httpInteractionAt(firstRecordTime),
            httpInteractionAt(firstRecordTime),
            dnsInteractionAt(dnsRecordTime))
        .inOrder();
  }

  @Test
  public void add_dnsFloodAtPerEntryCap_stillRecordsOneHttpInteraction() {
    useBoundedCache(TEN_SECONDS, 3, 4);
    Instant firstRecordTime = fakeUtcClock.instant();
    for (int i = 0; i < 10; i++) {
      interactionStore.add(FAKE_CBID, InteractionType.DNS_INTERACTION);
    }

    fakeUtcClock.advance(Duration.ofSeconds(1));
    Instant httpRecordTime = fakeUtcClock.instant();
    interactionStore.add(FAKE_CBID, InteractionType.HTTP_INTERACTION);
    interactionStore.add(FAKE_CBID, InteractionType.HTTP_INTERACTION);
    interactionStore.add(FAKE_CBID, InteractionType.DNS_INTERACTION);

    assertThat(interactionStore.get(FAKE_CBID))
        .containsExactly(
            dnsInteractionAt(firstRecordTime),
            dnsInteractionAt(firstRecordTime),
            dnsInteractionAt(firstRecordTime),
            httpInteractionAt(httpRecordTime))
        .inOrder();
  }

  @Test
  public void add_perEntryCapOfOne_dropsOtherInteractionTypeWhenFull() {
    useBoundedCache(TEN_SECONDS, 3, 1);
    Instant firstRecordTime = fakeUtcClock.instant();

    interactionStore.add(FAKE_CBID, InteractionType.HTTP_INTERACTION);
    interactionStore.add(FAKE_CBID, InteractionType.DNS_INTERACTION);

    assertThat(interactionStore.get(FAKE_CBID)).containsExactly(httpInteractionAt(firstRecordTime));
  }

  @Test
  public void add_cappedCbidAfterTtl_isRemovedByCleanup() {
    useBoundedCache(TEN_SECONDS, 3, 2);
    interactionStore.add(FAKE_CBID, InteractionType.HTTP_INTERACTION);
    fakeUtcClock.advance(Duration.ofSeconds(9));
    interactionStore.add(FAKE_CBID, InteractionType.HTTP_INTERACTION);
    interactionStore.add(FAKE_CBID, InteractionType.DNS_INTERACTION);

    fakeUtcClock.advance(Duration.ofSeconds(2));
    storageBackend.cleanup();

    assertThat(data).isEmpty();
  }

  @Test
  public void add_atMaxEntriesWithExpiredEntries_evictsExpiredEntriesWithoutManualCleanup() {
    useBoundedCache(TEN_SECONDS, 3, 4);
    for (int i = 0; i < 3; i++) {
      interactionStore.add(cbid(i), InteractionType.HTTP_INTERACTION);
    }
    interactionStore.add(cbid(3), InteractionType.HTTP_INTERACTION);

    fakeUtcClock.advance(TEN_SECONDS.plus(TtlCache.OPPORTUNISTIC_CLEANUP_COOLDOWN));
    interactionStore.add(cbid(4), InteractionType.DNS_INTERACTION);

    assertThat(data.keySet()).containsExactly(cbid(4));
    assertThat(interactionStore.get(cbid(4)))
        .containsExactly(dnsInteractionAt(fakeUtcClock.instant()));
  }

  @Test
  public void add_atMaxEntriesWithinCleanupCooldown_skipsOpportunisticCleanup() {
    useBoundedCache(TEN_SECONDS, 3, 4);
    for (int i = 0; i < 3; i++) {
      interactionStore.add(cbid(i), InteractionType.HTTP_INTERACTION);
    }
    // At capacity with unexpired entries: the opportunistic cleanup runs but evicts nothing.
    fakeUtcClock.advance(Duration.ofMillis(9_500));
    interactionStore.add(cbid(3), InteractionType.HTTP_INTERACTION);

    // Entries are now expired, but the previous cleanup ran less than the cooldown ago.
    fakeUtcClock.advance(Duration.ofMillis(700));
    interactionStore.add(cbid(4), InteractionType.HTTP_INTERACTION);
    ImmutableSet<String> cbidsWithinCooldown = ImmutableSet.copyOf(data.keySet());

    fakeUtcClock.advance(Duration.ofMillis(500));
    interactionStore.add(cbid(5), InteractionType.HTTP_INTERACTION);

    assertThat(cbidsWithinCooldown).containsExactly(cbid(0), cbid(1), cbid(2));
    assertThat(data.keySet()).containsExactly(cbid(5));
  }

  @Test
  public void cleanup_atMaxEntriesAfterTtl_reclaimsCapacityForNewCbids() {
    useBoundedCache(TEN_SECONDS, 3, 4);
    for (int i = 0; i < 3; i++) {
      interactionStore.add(cbid(i), InteractionType.HTTP_INTERACTION);
    }

    fakeUtcClock.advance(Duration.ofSeconds(11));
    storageBackend.cleanup();
    for (int i = 3; i < 7; i++) {
      interactionStore.add(cbid(i), InteractionType.DNS_INTERACTION);
    }

    assertThat(data.keySet()).containsExactly(cbid(3), cbid(4), cbid(5));
  }

  @Test
  public void delete_atMaxEntries_freesCapacityForNewCbid() {
    useBoundedCache(TEN_SECONDS, 2, 4);
    interactionStore.add(cbid(0), InteractionType.HTTP_INTERACTION);
    interactionStore.add(cbid(1), InteractionType.HTTP_INTERACTION);

    interactionStore.delete(cbid(0));
    interactionStore.delete(cbid(0));
    interactionStore.add(cbid(2), InteractionType.HTTP_INTERACTION);
    interactionStore.add(cbid(3), InteractionType.HTTP_INTERACTION);

    assertThat(data.keySet()).containsExactly(cbid(1), cbid(2));
  }

  @Test
  public void get_afterSubsequentAdds_returnsUnchangedSnapshot() {
    interactionStore.add(FAKE_CBID, InteractionType.HTTP_INTERACTION);
    ImmutableList<Interaction> snapshot = interactionStore.get(FAKE_CBID);

    interactionStore.add(FAKE_CBID, InteractionType.DNS_INTERACTION);

    assertThat(snapshot).hasSize(1);
    assertThat(interactionStore.get(FAKE_CBID)).hasSize(2);
  }

  @Test
  public void concurrentAddGetAndCleanup_isThreadSafeAndStaysBounded() throws Exception {
    int maxEntries = 64;
    int maxInteractionsPerEntry = 4;
    int iterations = 5_000;
    int writerThreads = 4;
    int readerThreads = 2;
    useBoundedCache(TEN_SECONDS, maxEntries, maxInteractionsPerEntry);
    ImmutableList<String> hotCbids =
        IntStream.range(0, 8)
            .mapToObj(InMemoryInteractionStoreTest::cbid)
            .collect(toImmutableList());
    CountDownLatch startSignal = new CountDownLatch(1);
    List<Callable<Void>> tasks = new ArrayList<>();
    for (int t = 0; t < writerThreads; t++) {
      int writerId = t;
      tasks.add(() -> {
        startSignal.await();
        for (int i = 0; i < iterations; i++) {
          InteractionType type =
              i % 3 == 0 ? InteractionType.DNS_INTERACTION : InteractionType.HTTP_INTERACTION;
          storageBackend.add(hotCbids.get(i % hotCbids.size()), type);
          storageBackend.add(cbid(hotCbids.size() + writerId * iterations + i), type);
        }
        return null;
      });
    }
    for (int t = 0; t < readerThreads; t++) {
      tasks.add(() -> {
        startSignal.await();
        for (int i = 0; i < iterations; i++) {
          ImmutableList<Interaction> interactions =
              storageBackend.get(hotCbids.get(i % hotCbids.size()));
          assertThat(interactions.size()).isAtMost(maxInteractionsPerEntry);
          for (Interaction interaction : interactions) {
            assertThat(interaction.getIsHttpInteraction() || interaction.getIsDnsInteraction())
                .isTrue();
          }
        }
        return null;
      });
    }
    tasks.add(() -> {
      startSignal.await();
      for (int i = 0; i < iterations / 10; i++) {
        fakeUtcClock.advance(Duration.ofSeconds(1));
        storageBackend.cleanup();
      }
      return null;
    });
    ExecutorService executor = Executors.newFixedThreadPool(tasks.size());
    try {
      List<Future<Void>> futures = new ArrayList<>();
      for (Callable<Void> task : tasks) {
        futures.add(executor.submit(task));
      }
      startSignal.countDown();
      for (Future<Void> future : futures) {
        future.get(60, SECONDS);
      }
    } finally {
      executor.shutdownNow();
    }

    assertThat(data.size()).isAtMost(maxEntries);
    for (ImmutableList<Interaction> interactions : data.values()) {
      assertThat(interactions.size()).isAtMost(maxInteractionsPerEntry);
    }
    // Capacity accounting must stay exact after the race: once every entry has expired and been
    // cleaned up, the full capacity is reusable.
    fakeUtcClock.advance(TEN_SECONDS.plusSeconds(1));
    storageBackend.cleanup();
    assertThat(data).isEmpty();
    for (int i = 0; i < maxEntries + 1; i++) {
      storageBackend.add(cbid(1_000_000 + i), InteractionType.HTTP_INTERACTION);
    }
    assertThat(data).hasSize(maxEntries);
    assertThat(storageBackend.droppedCbidCount()).isGreaterThan(0L);
  }

  @Test
  public void add_cbidsDroppedAtCapacity_countsEveryDropAndThrottlesWarnings() {
    useBoundedCache(Duration.ofHours(1), 1, 4);
    interactionStore.add(cbid(0), InteractionType.HTTP_INTERACTION);
    WarningRecorder warningRecorder = new WarningRecorder();
    // The store's logger is registered once InMemoryInteractionStore is initialized in setup().
    LogManager.getLogManager().getLogger(STORE_LOGGER_NAME).addHandler(warningRecorder);
    try {
      interactionStore.add(cbid(1), InteractionType.HTTP_INTERACTION);
      ImmutableList<String> warningsAfterFirstDrop = warningRecorder.messages();
      long droppedAfterFirstDrop = storageBackend.droppedCbidCount();

      interactionStore.add(cbid(2), InteractionType.DNS_INTERACTION);
      fakeUtcClock.advance(TtlCache.DROP_WARNING_COOLDOWN.minusMillis(1));
      interactionStore.add(cbid(3), InteractionType.HTTP_INTERACTION);
      ImmutableList<String> warningsWithinCooldown = warningRecorder.messages();
      long droppedWithinCooldown = storageBackend.droppedCbidCount();

      fakeUtcClock.advance(Duration.ofMillis(1));
      interactionStore.add(cbid(4), InteractionType.HTTP_INTERACTION);

      assertThat(droppedAfterFirstDrop).isEqualTo(1);
      assertThat(warningsAfterFirstDrop).hasSize(1);
      assertThat(warningsAfterFirstDrop.get(0)).contains(cbid(1));
      assertThat(warningsAfterFirstDrop.get(0)).contains("total dropped: 1");
      assertThat(droppedWithinCooldown).isEqualTo(3);
      assertThat(warningsWithinCooldown).isEqualTo(warningsAfterFirstDrop);
      assertThat(storageBackend.droppedCbidCount()).isEqualTo(4);
      assertThat(warningRecorder.messages()).hasSize(2);
      assertThat(warningRecorder.messages().get(1)).contains(cbid(4));
      assertThat(warningRecorder.messages().get(1)).contains("total dropped: 4");
      assertThat(data.keySet()).containsExactly(cbid(0));
    } finally {
      LogManager.getLogManager().getLogger(STORE_LOGGER_NAME).removeHandler(warningRecorder);
    }
  }

  @Test
  public void add_cbidInsertedDuringOpportunisticCleanup_recordsInteractionWithoutDropping() {
    InsertOnFirstEntrySetMap racingMap =
        new InsertOnFirstEntrySetMap(
            cbid(2), ImmutableList.of(httpInteractionAt(fakeUtcClock.instant())));
    data = racingMap;
    useBoundedCache(Duration.ofHours(1), 2, 4);
    interactionStore.add(cbid(0), InteractionType.HTTP_INTERACTION);
    interactionStore.add(cbid(1), InteractionType.HTTP_INTERACTION);

    // At capacity, an existing CBID is recorded without scanning the map for expired entries.
    interactionStore.add(cbid(0), InteractionType.DNS_INTERACTION);
    int entrySetCallsForExistingCbid = racingMap.entrySetCalls();
    // The opportunistic cleanup finds no expired entries, but a racing writer inserts the CBID.
    interactionStore.add(cbid(2), InteractionType.DNS_INTERACTION);

    assertThat(entrySetCallsForExistingCbid).isEqualTo(0);
    assertThat(racingMap.entrySetCalls()).isEqualTo(1);
    assertThat(storageBackend.droppedCbidCount()).isEqualTo(0);
    assertThat(interactionStore.get(cbid(0)))
        .containsExactly(
            httpInteractionAt(fakeUtcClock.instant()), dnsInteractionAt(fakeUtcClock.instant()))
        .inOrder();
    assertThat(interactionStore.get(cbid(2)))
        .containsExactly(
            httpInteractionAt(fakeUtcClock.instant()), dnsInteractionAt(fakeUtcClock.instant()))
        .inOrder();
  }

  private static String cbid(int index) {
    return String.format("%056x", index);
  }

  private TtlCache newBoundedCache(Duration ttl, int maxEntries, int maxInteractionsPerEntry) {
    return new TtlCache(
        data,
        fakeUtcClock,
        InMemoryStorageConfig.fromRawData(
            ImmutableMap.of(
                "interaction_ttl_secs", (int) ttl.toSeconds(), "cleanup_interval_secs", 10)),
        maxEntries,
        maxInteractionsPerEntry);
  }

  private void useBoundedCache(Duration ttl, int maxEntries, int maxInteractionsPerEntry) {
    storageBackend = newBoundedCache(ttl, maxEntries, maxInteractionsPerEntry);
    interactionStore = new InMemoryInteractionStore(storageBackend);
  }

  private static Interaction httpInteractionAt(Instant recordTime) {
    return Interaction.newBuilder()
        .setIsHttpInteraction(true)
        .setRecordTime(Timestamps.fromMillis(recordTime.toEpochMilli()))
        .build();
  }

  private static Interaction dnsInteractionAt(Instant recordTime) {
    return Interaction.newBuilder()
        .setIsDnsInteraction(true)
        .setRecordTime(Timestamps.fromMillis(recordTime.toEpochMilli()))
        .build();
  }

  /**
   * A map that inserts one CBID the first time {@link #entrySet} is called, as a writer racing with
   * {@link TtlCache#cleanup} would.
   */
  private static final class InsertOnFirstEntrySetMap
      extends ConcurrentHashMap<String, ImmutableList<Interaction>> {
    private static final long serialVersionUID = 1L;

    private final String cbidToInsert;
    private final ImmutableList<Interaction> interactionsToInsert;
    private final AtomicInteger entrySetCalls = new AtomicInteger();

    InsertOnFirstEntrySetMap(String cbidToInsert, ImmutableList<Interaction> interactionsToInsert) {
      this.cbidToInsert = cbidToInsert;
      this.interactionsToInsert = interactionsToInsert;
    }

    @Override
    public Set<Map.Entry<String, ImmutableList<Interaction>>> entrySet() {
      if (entrySetCalls.getAndIncrement() == 0) {
        putIfAbsent(cbidToInsert, interactionsToInsert);
      }
      return super.entrySet();
    }

    int entrySetCalls() {
      return entrySetCalls.get();
    }
  }

  /** Records the formatted messages of {@code WARNING} and more severe log records. */
  private static final class WarningRecorder extends Handler {
    private final SimpleFormatter formatter = new SimpleFormatter();
    private final List<String> messages = new CopyOnWriteArrayList<>();

    @Override
    public void publish(LogRecord logRecord) {
      if (logRecord.getLevel().intValue() >= Level.WARNING.intValue()) {
        messages.add(formatter.formatMessage(logRecord));
      }
    }

    @Override
    public void flush() {}

    @Override
    public void close() {}

    ImmutableList<String> messages() {
      return ImmutableList.copyOf(messages);
    }
  }
}
