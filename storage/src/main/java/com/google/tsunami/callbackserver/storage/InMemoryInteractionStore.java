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

import static java.util.concurrent.TimeUnit.MILLISECONDS;

import com.google.common.collect.ImmutableList;
import com.google.common.flogger.GoogleLogger;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.inject.AbstractModule;
import com.google.inject.Provides;
import com.google.protobuf.util.Timestamps;
import com.google.tsunami.callbackserver.common.config.InMemoryStorageConfig;
import com.google.tsunami.callbackserver.common.time.UtcClock;
import com.google.tsunami.callbackserver.proto.Interaction;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.inject.Inject;
import javax.inject.Qualifier;
import javax.inject.Singleton;

/**
 * An in-memory implementation of the {@link InteractionStore}, which under the hood uses a
 * thread-safe hashmap as the storage backend.
 */
public final class InMemoryInteractionStore implements InteractionStore {
  private static final GoogleLogger logger = GoogleLogger.forEnclosingClass();

  private final TtlCache storage;

  @Inject
  InMemoryInteractionStore(@InMemoryStorageBackend TtlCache storage) {
    this.storage = storage;
  }

  @Override
  public void add(String cbid, InteractionType type) {
    storage.add(cbid, type);
  }

  @Override
  public ImmutableList<Interaction> get(String cbid) {
    return storage.get(cbid);
  }

  @Override
  public void delete(String cbid) {
    storage.delete(cbid);
  }

  @SuppressWarnings("ExposedPrivateType")
  public static InMemoryStorageModule getModule(InMemoryStorageConfig config) {
    return new InMemoryStorageModule(config);
  }

  @SuppressWarnings("ExposedPrivateType")
  public static InMemoryStorageModule getModuleForTesting() {
    return new InMemoryStorageModule(InMemoryStorageConfig.createForTesting());
  }

  private static class InMemoryStorageModule extends AbstractModule {

    private final InMemoryStorageConfig config;

    private InMemoryStorageModule(InMemoryStorageConfig config) {
      this.config = config;
    }

    @Override
    protected void configure() {
      bind(InteractionStore.class).to(InMemoryInteractionStore.class);
    }

    @Provides
    @Singleton
    @InMemoryStorageBackend
    TtlCache providesInMemoryStorageBackend(@UtcClock Clock utcClock) {
      TtlCache cache = new TtlCache(new ConcurrentHashMap<>(), utcClock, config);
      cache.init();
      return cache;
    }
  }

  static final class TtlCache {
    /** Maximum number of distinct CBIDs retained at any time. */
    static final int MAX_ENTRIES = 100_000;

    /** Maximum number of interactions retained for a single CBID. */
    static final int MAX_INTERACTIONS_PER_ENTRY = 32;

    /** Minimum time between two cleanups triggered by {@link #add} while the cache is full. */
    static final Duration OPPORTUNISTIC_CLEANUP_COOLDOWN = Duration.ofSeconds(1);

    /** Minimum time between two warnings about CBIDs dropped at capacity. */
    static final Duration DROP_WARNING_COOLDOWN = Duration.ofMinutes(1);

    private final ConcurrentHashMap<String, ImmutableList<Interaction>> storage;
    private final Duration interactionTtl;
    private final Duration cleanupInterval;
    private final Clock utcClock;
    private final int maxEntries;
    private final int maxInteractionsPerEntry;

    /**
     * Number of CBIDs in {@link #storage}. A slot is reserved before a CBID is inserted and
     * released only after it is removed, so concurrent writers can never exceed {@link
     * #maxEntries}.
     */
    private final AtomicInteger entryCount;

    private final AtomicBoolean opportunisticCleanupInProgress = new AtomicBoolean(false);
    private volatile Instant lastOpportunisticCleanup = Instant.MIN;
    private final AtomicLong droppedCbidCount = new AtomicLong(0);
    private final AtomicReference<Instant> lastDropWarningTime = new AtomicReference<>(Instant.MIN);

    /** Executor which schedules the cleanup threads */
    @SuppressWarnings("ThreadPriorityCheck")
    private final ScheduledExecutorService scheduler =
        Executors.newSingleThreadScheduledExecutor(
            new ThreadFactoryBuilder()
                .setNameFormat(this.getClass().getSimpleName() + "-%d")
                .setPriority(Thread.NORM_PRIORITY + 1)
                .build());

    TtlCache(
        ConcurrentHashMap<String, ImmutableList<Interaction>> storage,
        Clock utcClock,
        InMemoryStorageConfig config) {
      this(storage, utcClock, config, MAX_ENTRIES, MAX_INTERACTIONS_PER_ENTRY);
    }

    TtlCache(
        ConcurrentHashMap<String, ImmutableList<Interaction>> storage,
        Clock utcClock,
        InMemoryStorageConfig config,
        int maxEntries,
        int maxInteractionsPerEntry) {
      if (maxEntries <= 0) {
        throw new IllegalArgumentException("maxEntries must be positive, got " + maxEntries);
      }
      if (maxInteractionsPerEntry <= 0) {
        throw new IllegalArgumentException(
            "maxInteractionsPerEntry must be positive, got " + maxInteractionsPerEntry);
      }
      this.storage = storage;
      this.utcClock = utcClock;
      this.interactionTtl = config.interactionTtl();
      this.cleanupInterval = config.interactionCleanupInterval();
      this.maxEntries = maxEntries;
      this.maxInteractionsPerEntry = maxInteractionsPerEntry;
      this.entryCount = new AtomicInteger(storage.size());
    }

    void add(String cbid, InteractionType type) {
      if (entryCount.get() >= maxEntries && !storage.containsKey(cbid)) {
        maybeCleanupWhenFull();
        // Another writer may have inserted this CBID during the cleanup, so check it again.
        if (entryCount.get() >= maxEntries && !storage.containsKey(cbid)) {
          // Drop new CBIDs at capacity so unauthenticated floods cannot exhaust the heap.
          recordDroppedCbid(cbid);
          return;
        }
      }

      Interaction interaction = newInteraction(type);
      storage.compute(
          cbid,
          (k, v) -> {
            if (v == null) {
              if (tryReserveEntry()) {
                return ImmutableList.of(interaction);
              }
              recordDroppedCbid(cbid);
              return null;
            }
            return appendBounded(v, interaction, type);
          });
    }

    /** Returns the total number of new CBIDs dropped because the cache was at capacity. */
    long droppedCbidCount() {
      return droppedCbidCount.get();
    }

    ImmutableList<Interaction> get(String cbid) {
      return storage.getOrDefault(cbid, ImmutableList.of());
    }

    void delete(String cbid) {
      if (storage.remove(cbid) != null) {
        entryCount.decrementAndGet();
      }
    }

    void init() {
      @SuppressWarnings("unused")
      Future<?> ignored =
          scheduler.scheduleAtFixedRate(
              this::cleanup, cleanupInterval.toMillis(), cleanupInterval.toMillis(), MILLISECONDS);
    }

    void cleanup() {
      for (Map.Entry<String, ImmutableList<Interaction>> entry : storage.entrySet()) {
        // Only the exact list that was checked is removed. A list replaced concurrently keeps its
        // earliest (already expired) interaction and is removed by a later cleanup.
        if (isExpired(entry.getValue()) && storage.remove(entry.getKey(), entry.getValue())) {
          entryCount.decrementAndGet();
        }
      }
    }

    /**
     * Reclaims expired CBIDs when the cache is full, at most once per {@link
     * #OPPORTUNISTIC_CLEANUP_COOLDOWN}, so a cache full of unexpired CBIDs does not trigger a full
     * scan on every request.
     */
    private void maybeCleanupWhenFull() {
      if (!opportunisticCleanupInProgress.compareAndSet(false, true)) {
        return;
      }
      try {
        Instant now = utcClock.instant();
        if (now.isBefore(lastOpportunisticCleanup.plus(OPPORTUNISTIC_CLEANUP_COOLDOWN))) {
          return;
        }
        lastOpportunisticCleanup = now;
        cleanup();
      } finally {
        opportunisticCleanupInProgress.set(false);
      }
    }

    /**
     * Counts a CBID dropped at capacity and logs a warning at most once per {@link
     * #DROP_WARNING_COOLDOWN}, so a flood cannot also flood the logs.
     */
    private void recordDroppedCbid(String cbid) {
      long totalDropped = droppedCbidCount.incrementAndGet();
      Instant now = utcClock.instant();
      Instant previousWarningTime = lastDropWarningTime.get();
      if (!now.isBefore(previousWarningTime.plus(DROP_WARNING_COOLDOWN))
          && lastDropWarningTime.compareAndSet(previousWarningTime, now)) {
        logger.atWarning().log(
            "InMemoryInteractionStore at capacity (%d CBIDs); "
                + "dropping new CBID %s (total dropped: %d)",
            maxEntries, cbid, totalDropped);
      }
    }

    private boolean tryReserveEntry() {
      int current;
      do {
        current = entryCount.get();
        if (current >= maxEntries) {
          return false;
        }
      } while (!entryCount.compareAndSet(current, current + 1));
      return true;
    }

    private ImmutableList<Interaction> appendBounded(
        ImmutableList<Interaction> interactions, Interaction interaction, InteractionType type) {
      if (interactions.size() < maxInteractionsPerEntry) {
        return ImmutableList.<Interaction>builderWithExpectedSize(interactions.size() + 1)
            .addAll(interactions)
            .add(interaction)
            .build();
      }
      // At capacity, only make room for an interaction type the CBID has not recorded yet, so
      // flooding one type cannot hide the other. The earliest interaction drives TTL expiry and is
      // always kept.
      if (maxInteractionsPerEntry < 2 || containsType(interactions, type)) {
        return interactions;
      }
      return ImmutableList.<Interaction>builderWithExpectedSize(maxInteractionsPerEntry)
          .addAll(interactions.subList(0, maxInteractionsPerEntry - 1))
          .add(interaction)
          .build();
    }

    private static boolean containsType(
        ImmutableList<Interaction> interactions, InteractionType type) {
      boolean isHttp = type == InteractionType.HTTP_INTERACTION;
      return interactions.stream()
          .anyMatch(interaction ->
              isHttp ? interaction.getIsHttpInteraction() : interaction.getIsDnsInteraction());
    }

    private Interaction newInteraction(InteractionType type) {
      return Interaction.newBuilder()
          .setRecordTime(Timestamps.fromMillis(utcClock.instant().toEpochMilli()))
          .setIsHttpInteraction(type == InteractionType.HTTP_INTERACTION)
          .setIsDnsInteraction(type == InteractionType.DNS_INTERACTION)
          .build();
    }

    @SuppressWarnings("ProtoTimestampGetSecondsGetNano")
    private boolean isExpired(List<Interaction> interactions) {
      return interactions.stream()
          .anyMatch(
              interaction -> {
                Instant recordTime =
                    Instant.ofEpochSecond(
                        interaction.getRecordTime().getSeconds(),
                        interaction.getRecordTime().getNanos());
                return Instant.now(utcClock).isAfter(recordTime.plus(interactionTtl));
              });
    }
  }

  @Qualifier
  @Retention(RetentionPolicy.RUNTIME)
  @interface InMemoryStorageBackend {}
}
