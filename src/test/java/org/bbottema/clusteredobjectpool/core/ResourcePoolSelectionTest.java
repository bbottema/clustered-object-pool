package org.bbottema.clusteredobjectpool.core;

import org.bbottema.clusteredobjectpool.core.api.ResourceKey.ResourceClusterAndPoolKey;
import org.bbottema.clusteredobjectpool.cyclingstrategies.RoundRobinLoadBalancing;
import org.bbottema.genericobjectpool.Allocator;
import org.bbottema.genericobjectpool.AllocationContext;
import org.bbottema.genericobjectpool.ClaimControl;
import org.bbottema.genericobjectpool.ClaimOptions;
import org.bbottema.genericobjectpool.PoolableObject;
import org.bbottema.genericobjectpool.util.Timeout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResourcePoolSelectionTest {

	private final ExecutorService workers = Executors.newCachedThreadPool();
	private final List<ResourceClusters<String, String, String>> owned = new ArrayList<>();
	private final AtomicInteger allocations = new AtomicInteger();
	private final AtomicInteger selections = new AtomicInteger();
	private final AtomicReference<AllocationContext> allocationContext = new AtomicReference<>();

	@Test
	void trySelectionAndClaimDistinguishContentionFromExpiry() throws Exception {
		final ResourceClusters<String, String, String> cluster = clusters(strategy());
		register(cluster, "A", "B");
		final AtomicInteger waits = new AtomicInteger();
		final ClaimOptions options = ClaimOptions.withTimeout(5, SECONDS).onCapacityWait(waits::incrementAndGet);
		final ClaimOptions expired = ClaimOptions.withTimeout(0, SECONDS);
		final ResourcePoolSelection<String, String> first = cluster.trySelectPoolFromCluster("cluster", options).get();
		final PoolableObject<String> held = first.tryClaim(options).get();
		try {
			assertThat(first.tryClaim(options)).isEmpty();
			assertThat(cluster.trySelectPoolFromCluster("cluster", options, first.getPoolKey()::equals)).isEmpty();
			assertThat(cluster.trySelectPoolFromCluster("cluster", options).get().getPoolKey()).isNotEqualTo(first.getPoolKey());
			assertThat(cluster.trySelectPoolFromCluster("cluster", options, key -> false)).isEmpty();
			assertThatThrownBy(() -> first.tryClaim(expired)).isInstanceOf(java.util.concurrent.TimeoutException.class);
			assertThatThrownBy(() -> cluster.trySelectPoolFromCluster("cluster", expired)).isInstanceOf(java.util.concurrent.TimeoutException.class);
			assertThat(waits.get()).isZero();
		} finally {
			held.release();
		}
		assertThat(first.awaitCapacity(options)).isTrue();
		assertThat(first.awaitCapacity(expired)).isFalse();
		assertClaim(first, first.getPoolKey());
	}

	@Test
	void waitingForTheSelectedPoolSurvivesAReturnDuringRegistration() throws Exception {
		final ResourceClusters<String, String, String> cluster = clusters(strategy());
		register(cluster, "A", "B");
		final ResourcePoolSelection<String, String> first = cluster.selectPool(key("A"));
		final PoolableObject<String> held = first.claim();
		final AtomicInteger waits = new AtomicInteger();
		assertThat(first.awaitCapacity(ClaimOptions.withTimeout(3, SECONDS).onCapacityWait(() -> {
			waits.incrementAndGet();
			held.release();
		}))).isTrue();
		assertThat(waits.get()).isOne();
		assertClaim(first, "A");
	}

	@Test
	void eachNewWaitReportsTheSameFullPoolAfterASpuriousWakeOrLostOpening() throws Exception {
		final ResourceClusters<String, String, String> cluster = clusters(strategy());
		register(cluster, "A");
		final ResourcePoolSelection<String, String> selected = cluster.selectPool(key("A"));
		final AtomicReference<PoolableObject<String>> held = new AtomicReference<>(selected.claim());
		final AtomicInteger waits = new AtomicInteger();
		final List<Boolean> room = new ArrayList<>();
		try {
			final ClaimOptions options = ClaimOptions.withTimeout(5, SECONDS).onCapacityWait(() -> {
				room.add(selected.hasCapacity());
				switch (waits.incrementAndGet()) {
					case 1:
						register(cluster, "B");
						break;
					case 2:
						held.getAndSet(null).release();
						try {
							held.set(selected.claim());
						} catch (InterruptedException interrupted) {
							Thread.currentThread().interrupt();
						}
						break;
					default:
						held.getAndSet(null).release();
				}
			});
			assertThat(selected.awaitCapacity(options)).isTrue();
			assertThat(room).containsExactly(false, false, false);
			assertThat(selected.hasCapacity()).isTrue();
			assertClaim(selected, "A");
			assertThat(allocations).hasValue(1);
		} finally {
			if (held.get() != null) {
				held.get().release();
			}
		}
	}

	@Test
	void interruptedAndZeroWaitCallersLeaveTheOriginalRegistrationUsable() throws Exception {
		final ResourceClusters<String, String, String> cluster = clusters(strategy());
		register(cluster, "A");
		final ResourcePoolSelection<String, String> selected = cluster.selectPool(key("A"));
		final PoolableObject<String> held = selected.claim();
		try {
			final ClaimOptions options = ClaimOptions.withTimeout(3, SECONDS);
			assertThatThrownBy(() -> selected.awaitCapacity(options.onCapacityWait(Thread.currentThread()::interrupt)))
					.isInstanceOf(InterruptedException.class);
			assertThat(selected.awaitCapacity(ClaimOptions.withTimeout(0, SECONDS))).isFalse();
			assertThat(selected.hasCapacity()).isFalse();
		} finally {
			held.release();
		}
		assertClaim(selected, "A");
	}

	@Test
	void retirementWakesOnlyTheOldClaimAndCancellationDoesNotBorrow() throws Exception {
		final ResourceClusters<String, String, String> cluster = clusters(strategy());
		register(cluster, "A");
		final ResourcePoolSelection<String, String> first = cluster.selectPool(key("A"));
		final PoolableObject<String> held = first.claim();
		final ClaimControl stop = new ClaimControl();
		final ClaimOptions options = ClaimOptions.withTimeout(3, SECONDS);
		try {
			assertThatThrownBy(() -> first.awaitCapacity(options.withClaimControl(stop).onCapacityWait(stop::requestCancellation)))
					.isInstanceOf(CancellationException.class);
			assertThatThrownBy(() -> first.awaitCapacity(options.onCapacityWait(() -> cluster.shutdownPool("A"))))
					.isInstanceOf(IllegalStateException.class).hasMessageContaining("retired");
		} finally {
			held.release();
		}
		register(cluster, "A");
		assertThat(first.hasCapacity()).isFalse();
		assertThatThrownBy(() -> first.awaitCapacity(options)).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> first.tryClaim(options)).isInstanceOf(IllegalStateException.class);
		assertClaim(cluster.selectPool(key("A")), "A");
	}

	@Test
	void aChangeInEligibilityWakesBothSelectorsWithoutReleasingAResource() throws Exception {
		final ResourceClusters<String, String, String> cluster = clusters(strategy());
		register(cluster, "A", "B");
		final PoolableObject<String> held = cluster.claimResourceFromPool(key("A"));
		final Runnable recheck = cluster.eligibilitySignal("cluster");
		final AtomicBoolean enableB = new AtomicBoolean();
		final CountDownLatch waiting = new CountDownLatch(2);
		final AtomicInteger capacitySignals = new AtomicInteger();
		final ClaimOptions options = ClaimOptions.withTimeout(4, SECONDS).onCapacityWait(waiting::countDown);
		try (AutoCloseable ignored = cluster.onCapacityChange("cluster", capacitySignals::incrementAndGet)) {
			final Future<ResourcePoolSelection<String, String>> single = workers.submit(() ->
					cluster.selectPoolFromCluster("cluster", options, pool -> "A".equals(pool) || enableB.get()));
			final Future<List<ResourcePoolSelection<String, String>>> group = workers.submit(() ->
					cluster.selectPoolCandidates("cluster", options, pool -> "A".equals(pool) || enableB.get()));
			await(waiting);
			enableB.set(true);
			recheck.run();
			assertThat(single.get(2, SECONDS).getPoolKey()).isEqualTo("B");
			assertThat(group.get(2, SECONDS)).extracting(ResourcePoolSelection::getPoolKey).containsExactly("B", "A");
			assertThat(capacitySignals).hasValue(0);
			assertThat(allocations).hasValue(1);
		} finally {
			held.release();
		}
	}

	@Test
	void cancellingDuringTheLastEligibilityCheckTakesPrecedenceOverAnEmptyResult() throws Exception {
		final ResourceClusters<String, String, String> cluster = clusters(strategy());
		register(cluster, "A");
		final ClaimControl control = new ClaimControl();
		final ClaimOptions options = ClaimOptions.withoutTimeout().withClaimControl(control);
		assertThatThrownBy(() -> cluster.selectPoolFromCluster("cluster", options, pool -> {
			control.requestCancellation();
			return false;
		})).isInstanceOf(CancellationException.class);
		assertThat(allocations).hasValue(0);
		assertThat(selections).hasValue(0);
	}

	@Test
	void aRetiredClustersSignalCannotReachSelectorsUsingTheSameKeyLater() throws Exception {
		final ResourceClusters<String, String, String> cluster = clusters(strategy());
		register(cluster, "A");
		final Runnable retired = cluster.eligibilitySignal("cluster");
		cluster.shutdownPool("A").get(5, SECONDS);
		assertThat(cluster.removeEmptyCluster("cluster")).isTrue();
		assertThatThrownBy(() -> cluster.eligibilitySignal("cluster")).isInstanceOf(IllegalStateException.class);
		register(cluster, "A");
		final PoolableObject<String> held = cluster.claimResourceFromPool(key("A"));
		final AtomicInteger waits = new AtomicInteger();
		final ClaimOptions options = ClaimOptions.withTimeout(150, MILLISECONDS).onCapacityWait(() -> {
			if (waits.incrementAndGet() == 1) {
				retired.run();
			}
		});
		try {
			assertThat(cluster.selectPoolFromCluster("cluster", options)).isNull();
			assertThat(waits).hasValue(1);
		} finally {
			held.release();
		}
		assertClaim(cluster.selectPoolFromCluster("cluster"), "A");
	}

	@Test
	void aNewEligibilitySignalUsesTheSameBudgetAndHonorsCancellation() throws Exception {
		final ResourceClusters<String, String, String> cluster = clusters(strategy());
		register(cluster, "A");
		final PoolableObject<String> held = cluster.claimResourceFromPool(key("A"));
		final Runnable recheck = cluster.eligibilitySignal("cluster");
		final ClaimControl control = new ClaimControl();
		final AtomicInteger waits = new AtomicInteger();
		final ClaimOptions options = ClaimOptions.withTimeout(4, SECONDS).withClaimControl(control).onCapacityWait(() -> {
			if (waits.incrementAndGet() == 1) {
				recheck.run();
			} else {
				control.requestCancellation();
			}
		});
		try {
			assertThatThrownBy(() -> cluster.selectPoolFromCluster("cluster", options, pool -> true))
					.isInstanceOf(CancellationException.class);
			assertThat(waits).hasValue(2);
		} finally {
			held.release();
		}
		recheck.run();
		assertClaim(cluster.selectPoolFromCluster("cluster"), "A");
	}

	@Test
	void eligibilityChangesDuringInspectionAreNotLost() throws Exception {
		final ResourceClusters<String, String, String> cluster = clusters(strategy());
		register(cluster, "A", "B");
		final PoolableObject<String> held = cluster.claimResourceFromPool(key("A"));
		final AtomicBoolean changing = new AtomicBoolean(true);
		final Runnable signal = cluster.eligibilitySignal("cluster");
		try {
			final ClaimOptions options = ClaimOptions.withTimeout(2, SECONDS)
					.onCapacityWait(() -> { throw new AssertionError("Eligibility changed during inspection"); });
			final ResourcePoolSelection<String, String> selected = cluster.selectPoolFromCluster("cluster", options, pool -> {
				if ("B".equals(pool) && changing.getAndSet(false)) {
					signal.run();
					return false;
				}
				return true;
			});
			assertThat(selected.getPoolKey()).isEqualTo("B");
			assertThatThrownBy(() -> cluster.selectPoolFromCluster("cluster", options, pool -> false))
					.isInstanceOf(IllegalStateException.class).hasMessageContaining("eligible");
		} finally {
			held.release();
		}
	}

	@Test
	void aZeroClusterWaitCanSelectAndPrepareButNeverQueuesForABusyPool() throws Exception {
		final ResourceClusters<String, String, String> cluster = clusters(strategy(), new Timeout(0, SECONDS));
		register(cluster, "A");
		final AtomicInteger waits = new AtomicInteger();
		final ClaimOptions options = ClaimOptions.withTimeout(2, SECONDS).onCapacityWait(waits::incrementAndGet);
		assertThat(cluster.selectPoolFromCluster("cluster", ClaimOptions.withTimeout(0, SECONDS))).isNull();
		final ResourcePoolSelection<String, String> selection = cluster.selectPoolFromCluster("cluster", options);
		assertThat(selection).isNotNull();
		assertThat(cluster.selectPoolCandidates("cluster", options)).hasSize(1);
		assertThat(cluster.selectPool(key("A"), options)).isNotNull();
		final AllocationContext budget = options.start();
		final PoolableObject<String> held = selection.claimWithContext(budget);
		assertThat(held).isNotNull();
		try {
			assertThat(allocationContext.get().getClaimIdentity()).isSameAs(budget.getClaimIdentity());
			assertThat(cluster.selectPoolFromCluster("cluster", options)).isNull();
			assertThat(cluster.selectPoolCandidates("cluster", options)).isNull();
			assertThat(cluster.claimResourceFromCluster("cluster", options)).isNull();
			assertThat(cluster.claimResourceFromPool(key("A"), options)).isNull();
			assertThat(cluster.claimMatchingResourceFromPool(key("A"), any -> true, options)).isNull();
			assertThat(selection.claim(options)).isNull();
			assertThat(waits).hasValue(0);
		} finally {
			held.release();
		}
		assertThat(selection.claimWithContext(ClaimOptions.withTimeout(0, SECONDS).start())).isNull();
		final PoolableObject<String> reused = cluster.claimResourceFromCluster("cluster", options);
		assertThat(reused).isSameAs(held);
		reused.release();
		assertThat(allocations).hasValue(1);
	}

	@Test
	void customStrategyCanKeepItsPrimaryIdentityWhenOnlyPeersHaveCapacity() throws Exception {
		final AtomicReference<List<String>> visible = new AtomicReference<>();
		final ResourceClusters<String, String, String> cluster = clusters(new RoundRobinLoadBalancing<ResourcePool<String, String>>() {
			@Override public ResourcePool<String, String> cycleAvailable(final List<ResourcePool<String, String>> members,
					final Queue<ResourcePool<String, String>> available) {
				visible.set(java.util.Arrays.asList(members.get(0).getPoolKey(), available.element().getPoolKey()));
				return available.element();
			}
		});
		register(cluster, "A", "B", "C");
		final PoolableObject<String> a = cluster.claimResourceFromPool(key("A"));
		try {
			assertThat(cluster.selectPoolFromCluster("cluster").getPoolKey()).isEqualTo("B");
			assertThat(visible.get()).containsExactly("A", "B");
			assertThat(cluster.selectPoolCandidates("cluster", ClaimOptions.withoutTimeout(), "C"::equals)
					.get(0).getPoolKey()).isEqualTo("C");
			assertThat(visible.get()).containsExactly("A", "C");
		} finally {
			a.release();
		}
	}

	@Test
	void combinedClaimReconsidersAPoolThatLostItsPlaceDuringSelection() throws Exception {
		final CountDownLatch choosing = new CountDownLatch(1);
		final CountDownLatch resume = new CountDownLatch(1);
		final ResourceClusters<String, String, String> cluster = clusters(new RoundRobinLoadBalancing<ResourcePool<String, String>>() {
			@Override public ResourcePool<String, String> cycle(final Queue<ResourcePool<String, String>> pools) {
				choosing.countDown();
				await(resume);
				return super.cycle(pools);
			}
		});
		register(cluster, "A", "B");
		final Future<PoolableObject<String>> work = workers.submit(() ->
				cluster.claimResourceFromCluster("cluster", ClaimOptions.withTimeout(4, SECONDS)));
		await(choosing);
		final PoolableObject<String> a = cluster.claimResourceFromPool(key("A"));
		try {
			resume.countDown();
			final PoolableObject<String> result = work.get(2, SECONDS);
			assertThat(result.getAllocatedObject()).isEqualTo("B");
			result.release();
		} finally {
			a.release();
		}
	}

	@Test
	void waitingHookRunsOnlyAfterTheLastPlaceIsTaken() throws Exception {
		final ResourceClusters<String, String, String> cluster = clusters(strategy());
		register(cluster, "A", "B");
		final CountDownLatch waiting = new CountDownLatch(1);
		final ClaimOptions options = ClaimOptions.withTimeout(4, SECONDS).onCapacityWait(waiting::countDown);
		final PoolableObject<String> a = cluster.claimResourceFromCluster("cluster", options);
		final PoolableObject<String> b = cluster.claimResourceFromCluster("cluster", options);
		try {
			assertThat(waiting.getCount()).isOne();
			final Future<ResourcePoolSelection<String, String>> next = workers.submit(() ->
					cluster.selectPoolFromCluster("cluster", options));
			assertThat(waiting.await(2, SECONDS)).isTrue();
			b.release();
			assertThat(next.get(2, SECONDS).getPoolKey()).isEqualTo("B");
		} finally {
			a.release();
			b.release();
		}
	}

	@Test
	void checkingOrObservingCapacityDoesNotMoveTheCursor() throws Exception {
		final ResourceClusters<String, String, String> cluster = clusters(strategy());
		register(cluster, "A", "B");
		final AtomicInteger changes = new AtomicInteger();
		try (AutoCloseable ignored = cluster.onCapacityChange("cluster", changes::incrementAndGet)) {
			assertThat(cluster.hasCapacity("cluster")).isTrue();
			assertThat(cluster.hasCapacity("cluster", "B"::equals)).isTrue();
			assertThat(allocations.get()).isZero();
			assertThat(selections.get()).isZero();
			final PoolableObject<String> a = cluster.claimResourceFromCluster("cluster");
			try {
				assertThat(a.getAllocatedObject()).isEqualTo("A");
				assertThat(cluster.hasCapacity("cluster", "A"::equals)).isFalse();
				assertThat(cluster.hasCapacity("cluster")).isTrue();
			} finally {
				a.release();
			}
		}
		assertThat(changes.get()).isEqualTo(1);
		cluster.claimResourceFromCluster("cluster").release();
		assertThat(changes.get()).isEqualTo(1);
	}

	@Test
	void fullMemberCannotBlockSelectionOrCombinedClaim() throws Exception {
		final ResourceClusters<String, String, String> cluster = clusters(strategy());
		register(cluster, "A", "B");
		final PoolableObject<String> occupied = cluster.claimResourceFromPool(key("A"));
		try {
			assertThat(cluster.selectPoolFromCluster("cluster").getPoolKey()).isEqualTo("B");
			final PoolableObject<String> next = cluster.claimResourceFromCluster("cluster", ClaimOptions.withTimeout(1, SECONDS));
			assertThat(next.getAllocatedObject()).isEqualTo("B");
			next.release();
		} finally {
			occupied.release();
		}
	}

	@Test
	void releaseOfAnyFullMemberWakesAnUnpinnedClaim() throws Exception {
		final ResourceClusters<String, String, String> cluster = clusters(strategy());
		register(cluster, "A", "B");
		final PoolableObject<String> a = cluster.claimResourceFromPool(key("A"));
		final PoolableObject<String> b = cluster.claimResourceFromPool(key("B"));
		try {
			final Future<PoolableObject<String>> waiting = workers.submit(
					() -> cluster.claimResourceFromCluster("cluster", ClaimOptions.withTimeout(1, SECONDS)));
			b.release();
			final PoolableObject<String> claimed = waiting.get(3, SECONDS);
			assertThat(claimed).isNotNull();
			claimed.release();
		} finally {
			a.release();
		}
	}

	@Test
	void startedClaimKeepsItsIdentityAndDoesNotRestartAnExpiredBudget() throws Exception {
		final ResourceClusters<String, String, String> clusters = clusters(strategy());
		register(clusters, "one");
		final ResourcePoolSelection<String, String> selected = clusters.selectPoolFromCluster("cluster");
		assertThat(selected.claimWithContext(ClaimOptions.withTimeout(0, SECONDS).start())).isNull();
		assertThat(allocations.get()).isZero();
		final AllocationContext context = ClaimOptions.withoutTimeout().start();
		final PoolableObject<String> claimed = selected.claimWithContext(context);
		try {
			assertThat(allocationContext.get().getClaimIdentity()).isSameAs(context.getClaimIdentity());
			assertThat(allocationContext.get().getRemainingTime(SECONDS)).isLessThanOrEqualTo(5);
			assertThat(selections.get()).isEqualTo(1);
		} finally {
			claimed.release();
		}
	}

	@AfterEach
	void close() throws Exception {
		workers.shutdownNow();
		assertThat(workers.awaitTermination(5, SECONDS)).isTrue();
		for (final ResourceClusters<?, ?, ?> clusters : owned) {
			clusters.shutDown().get(5, SECONDS);
		}
	}

	@Test
	void selectionDoesNotAllocateAndClaimsDoNotCycleAgain() throws Exception {
		final ResourceClusters<String, String, String> clusters = clusters(strategy());
		register(clusters, "one", "two");
		final ResourcePoolSelection<String, String> one = clusters.selectPoolFromCluster("cluster");
		final ResourcePoolSelection<String, String> two = clusters.selectPoolFromCluster("cluster", ClaimOptions.withoutTimeout());
		assertThat(one.getPoolKey()).isEqualTo("one");
		assertThat(two.getPoolKey()).isEqualTo("two");
		assertThat(allocations.get()).isZero();
		assertThat(clusters.countLiveResources()).isZero();
		assertThat(selections.get()).isEqualTo(2);
		assertClaim(two, "two");
		assertClaim(one, "one");
		assertThat(selections.get()).isEqualTo(2);
		assertThat(clusters.selectPoolFromCluster("cluster").getPoolKey()).isEqualTo("one");
	}

	@Test
	void candidateTraversalIsFiniteAndDoesNotAdvanceOrdinarySelectionForEveryAlternative() throws Exception {
		final ResourceClusters<String, String, String> clusters = clusters(strategy());
		register(clusters, "one", "two", "three");
		final List<ResourcePoolSelection<String, String>> candidates = clusters.selectPoolCandidates("cluster");
		assertThat(candidates).extracting(ResourcePoolSelection::getPoolKey).containsExactly("one", "two", "three");
		assertThat(allocations.get()).isZero();
		assertThatThrownBy(() -> candidates.clear()).isInstanceOf(UnsupportedOperationException.class);
		assertThat(clusters.selectPoolFromCluster("cluster").getPoolKey()).isEqualTo("two");
		clusters.shutdownPool("two").get(5, SECONDS);
		register(clusters, "two", "four");
		assertThat(candidates).hasSize(3);
		assertThatThrownBy(candidates.get(1)::claim).isInstanceOf(IllegalStateException.class).hasMessageContaining("retired");
		assertClaim(candidates.get(2), "three");
	}

	@Test
	void missingSelectionNeverRegistersAnything() {
		final ResourceClusters<String, String, String> clusters = clusters(strategy());
		assertThatThrownBy(() -> clusters.selectPoolFromCluster("missing")).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> clusters.selectPool(key("missing"))).isInstanceOf(IllegalStateException.class);
		assertThat(clusters.isClusterRegistered("missing")).isFalse();
		assertThat(clusters.isClusterRegistered("cluster")).isFalse();
		assertThat(allocations.get()).isZero();
	}

	@Test
	void addressedSelectionDoesNotAdvanceTheClusterStrategy() throws Exception {
		final ResourceClusters<String, String, String> clusters = clusters(strategy());
		register(clusters, "one", "two");
		assertClaim(clusters.selectPool(key("two")), "two");
		assertThat(selections.get()).isZero();
		assertThat(clusters.selectPoolFromCluster("cluster").getPoolKey()).isEqualTo("one");
	}

	@Test
	void retirementDoesNotRedirectTheSelectionToANewRegistration() throws Exception {
		final ResourceClusters<String, String, String> clusters = clusters(strategy());
		register(clusters, "one");
		final ResourcePoolSelection<String, String> previous = clusters.selectPoolFromCluster("cluster");
		assertThat(previous.isCurrent()).isTrue();
		clusters.shutdownPool("one").get(5, SECONDS);
		register(clusters, "one");
		assertThat(previous.isCurrent()).isFalse();
		assertThatThrownBy(previous::claim).isInstanceOf(IllegalStateException.class).hasMessageContaining("retired");
		assertThatThrownBy(() -> previous.claim(ClaimOptions.withoutTimeout())).isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> previous.claimWithContext(ClaimOptions.withoutTimeout().start())).isInstanceOf(IllegalStateException.class);
		assertThat(allocations.get()).isZero();
		assertClaim(clusters.selectPoolFromCluster("cluster"), "one");
	}

	@Test
	void removalForgetsSettingsOnlyAfterTheLastPoolDrainsAndDoesNotReviveSelections() throws Exception {
		final ResourceClusters<String, String, String> clusters = clusters(strategy());
		final ClusterConfig<String, String, String> specific = ClusterConfig.<String, String, String>builder()
				.allocatorFactory(key -> new Allocator<String>() {
					@Override public String allocate() { return key.getPoolKey(); }
				}).defaultMaxPoolSize(3).defaultExpirationPolicy(value -> false).build();
		clusters.registerResourceCluster("cluster", specific);
		register(clusters, "one", "two");
		final ResourcePoolSelection<String, String> previous = clusters.selectPool(key("one"));
		assertThat(clusters.removeEmptyCluster("cluster")).isFalse();
		clusters.shutdownPool("one").get(5, SECONDS);
		assertThat(clusters.removeEmptyCluster("cluster")).isFalse();
		assertThat(clusters.getClusterConfig("cluster")).isSameAs(specific);
		clusters.shutdownPool("two").get(5, SECONDS);
		assertThat(clusters.isClusterRegistered("cluster")).isTrue(); // Shutdown alone keeps the established reusable-cluster contract.
		assertThat(clusters.removeEmptyCluster("cluster")).isTrue();
		assertThat(clusters.removeEmptyCluster("cluster")).isTrue();
		assertThat(clusters.isClusterRegistered("cluster")).isFalse();
		assertThat(clusters.getClusterConfig("cluster")).isSameAs(clusters.getClusterConfig());
		register(clusters, "one");
		assertThatThrownBy(previous::claim).isInstanceOf(IllegalStateException.class).hasMessageContaining("retired");
		assertClaim(clusters.selectPool(key("one")), "one");
	}

	@Test
	void registrationCapturedBeforeRemovalCannotCreateAnOrphanPool() throws Exception {
		final CountDownLatch preparing = new CountDownLatch(1);
		final CountDownLatch resume = new CountDownLatch(1);
		final ResourceClusters<String, String, String> clusters = clusters(new RoundRobinLoadBalancing<ResourcePool<String, String>>() {
			@Override
			public Queue<ResourcePool<String, String>> createCollectionForCycling() {
				preparing.countDown();
				await(resume);
				return super.createCollectionForCycling();
			}
		});
		try {
			final Future<?> registration = workers.submit(() -> register(clusters, "one"));
			await(preparing);
			assertThat(clusters.removeEmptyCluster("cluster")).isTrue();
			resume.countDown();
			assertThatThrownBy(() -> registration.get(5, SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
			assertThat(clusters.isClusterRegistered("cluster")).isFalse();
			assertThat(allocations).hasValue(0);
			register(clusters, "one");
			assertClaim(clusters.selectPool(key("one")), "one");
		} finally {
			resume.countDown();
		}
	}

	@Test
	void cancellationBeforeSelectionOrClaimAllocatesNothing() throws Exception {
		final ResourceClusters<String, String, String> clusters = clusters(strategy());
		register(clusters, "one");
		final ResourcePoolSelection<String, String> selected = clusters.selectPoolFromCluster("cluster");
		final ClaimControl control = new ClaimControl();
		control.requestCancellation();
		final ClaimOptions options = ClaimOptions.withoutTimeout().withClaimControl(control);
		assertThatThrownBy(() -> clusters.selectPoolFromCluster("cluster", options)).isInstanceOf(CancellationException.class);
		assertThatThrownBy(() -> clusters.selectPool(key("one"), options)).isInstanceOf(CancellationException.class);
		assertThatThrownBy(() -> selected.claim(options)).isInstanceOf(CancellationException.class);
		assertThatThrownBy(() -> selected.claimWithContext(options.start())).isInstanceOf(CancellationException.class);
		assertThat(selections.get()).isEqualTo(1);
		assertThat(allocations.get()).isZero();
		assertClaim(selected, "one");
	}

	@Test
	void cancelledSlowSelectionReleasesNoResourceAndDoesNotHoldRegistry() throws Exception {
		final CountDownLatch selecting = new CountDownLatch(1);
		final CountDownLatch resume = new CountDownLatch(1);
		final ResourceClusters<String, String, String> clusters = clusters(new RoundRobinLoadBalancing<ResourcePool<String, String>>() {
			@Override
			public ResourcePool<String, String> cycle(final Queue<ResourcePool<String, String>> pools) {
				selecting.countDown();
				await(resume);
				return super.cycle(pools);
			}
		});
		register(clusters, "one");
		final ClaimControl control = new ClaimControl();
		try {
			final Future<?> pending = workers.submit(() -> clusters.selectPoolFromCluster("cluster",
					ClaimOptions.withoutTimeout().withClaimControl(control)));
			await(selecting);
			register(clusters, "two");
			clusters.shutdownPool("one").get(5, SECONDS);
			control.requestCancellation();
			resume.countDown();
			assertThatThrownBy(() -> pending.get(5, SECONDS)).hasCauseInstanceOf(CancellationException.class);
			assertThat(allocations.get()).isZero();
			assertClaim(clusters.selectPool(key("two")), "two");
		} finally {
			resume.countDown();
		}
	}

	@Test
	void separateSelectionsCanClaimConcurrentlyAndTimeoutDoesNotPoisonThem() throws Exception {
		final ResourceClusters<String, String, String> clusters = clusters(strategy());
		register(clusters, "one");
		final ResourcePoolSelection<String, String> selected = clusters.selectPoolFromCluster("cluster");
		final PoolableObject<String> held = selected.claim();
		try {
			assertThat(workers.submit(() -> selected.claim(ClaimOptions.withTimeout(20, MILLISECONDS))).get(5, SECONDS)).isNull();
		} finally {
			held.release();
		}
		assertClaim(selected, "one");
		assertThat(allocations.get()).isEqualTo(1);
	}

	@Test
	void cancellationAndTimeoutCanLeaveTheSelectionGateWhileAnotherCallbackIsStillRunning() throws Exception {
		final CountDownLatch selecting = new CountDownLatch(1);
		final CountDownLatch resume = new CountDownLatch(1);
		final ResourceClusters<String, String, String> clusters = clusters(new RoundRobinLoadBalancing<ResourcePool<String, String>>() {
			@Override
			public ResourcePool<String, String> cycle(final Queue<ResourcePool<String, String>> pools) {
				selecting.countDown();
				await(resume);
				return super.cycle(pools);
			}
		});
		register(clusters, "one");
		try {
			final Future<?> first = workers.submit(() -> clusters.selectPoolFromCluster("cluster"));
			await(selecting);
			final Future<?> timed = workers.submit(() -> clusters.selectPoolFromCluster("cluster", ClaimOptions.withTimeout(20, MILLISECONDS)));
			assertThat(timed.get(5, SECONDS)).isNull();
			final ClaimControl control = new ClaimControl();
			final Future<?> cancelled = workers.submit(() -> clusters.selectPoolFromCluster("cluster",
					ClaimOptions.withoutTimeout().withClaimControl(control)));
			control.requestCancellation();
			assertThatThrownBy(() -> cancelled.get(5, SECONDS)).hasCauseInstanceOf(CancellationException.class);
			assertThat(first.isDone()).isFalse();
			assertThat(allocations.get()).isZero();
			resume.countDown();
			assertThat(first.get(5, SECONDS)).isNotNull();
		} finally {
			resume.countDown();
		}
	}

	@Test
	void selectionDoesNotJoinInProgressPoolInitialization() throws Exception {
		final CountDownLatch creating = new CountDownLatch(1);
		final CountDownLatch resume = new CountDownLatch(1);
		final ResourceClusters<String, String, String> clusters = new ResourceClusters<>(ClusterConfig.<String, String, String>builder()
				.allocatorFactory(key -> {
					creating.countDown();
					await(resume);
					return new Allocator<String>() {
						@Override public String allocate() { allocations.incrementAndGet(); return key.getPoolKey(); }
					};
				}).defaultMaxPoolSize(1).defaultExpirationPolicy(value -> false).build());
		owned.add(clusters);
		try {
			final Future<?> registration = workers.submit(() -> register(clusters, "one"));
			await(creating);
			final ResourcePoolSelection<String, String> selected = workers.submit(() -> clusters.selectPoolFromCluster("cluster")).get(5, SECONDS);
			assertThat(selected.getPoolKey()).isEqualTo("one");
			assertThat(registration.isDone()).isFalse();
			assertThat(allocations.get()).isZero();
			resume.countDown();
			registration.get(5, SECONDS);
			assertClaim(selected, "one");
		} finally {
			resume.countDown();
		}
	}

	@Test
	void concurrentSelectionsBalanceWithoutAllocating() throws Exception {
		final ResourceClusters<String, String, String> clusters = clusters(strategy());
		register(clusters, "one", "two");
		final List<Future<String>> pending = new ArrayList<>();
		for (int index = 0; index < 100; index++) {
			pending.add(workers.submit(() -> clusters.selectPoolFromCluster("cluster").getPoolKey()));
		}
		final List<String> keys = new ArrayList<>();
		for (final Future<String> selection : pending) {
			keys.add(selection.get(5, SECONDS));
		}
		assertThat(keys.stream().filter("one"::equals).count()).isEqualTo(50);
		assertThat(keys.stream().filter("two"::equals).count()).isEqualTo(50);
		assertThat(allocations.get()).isZero();
	}

	private RoundRobinLoadBalancing<ResourcePool<String, String>> strategy() {
		return new RoundRobinLoadBalancing<ResourcePool<String, String>>() {
			@Override
			public ResourcePool<String, String> cycle(final Queue<ResourcePool<String, String>> pools) {
				selections.incrementAndGet();
				return super.cycle(pools);
			}
		};
	}

	private ResourceClusters<String, String, String> clusters(final RoundRobinLoadBalancing<ResourcePool<String, String>> strategy) {
		return clusters(strategy, new Timeout(5, SECONDS));
	}

	private ResourceClusters<String, String, String> clusters(final RoundRobinLoadBalancing<ResourcePool<String, String>> strategy,
			final Timeout claimTimeout) {
		final ResourceClusters<String, String, String> clusters = new ResourceClusters<>(ClusterConfig.<String, String, String>builder()
				.allocatorFactory(key -> new Allocator<String>() {
					@Override
					public String allocate() {
						allocations.incrementAndGet();
						return key.getPoolKey();
					}
					@Override
					public String allocate(final AllocationContext context) {
						allocationContext.set(context);
						return allocate();
					}
				}).defaultMaxPoolSize(1).defaultExpirationPolicy(value -> false).loadBalancingStrategy(strategy)
				.claimTimeout(claimTimeout).build());
		owned.add(clusters);
		return clusters;
	}

	private static void register(final ResourceClusters<String, String, String> clusters, final String... names) {
		for (final String name : names) {
			clusters.registerResourcePool(key(name));
		}
	}

	private static ResourceClusterAndPoolKey<String, String> key(final String pool) {
		return new ResourceClusterAndPoolKey<>("cluster", pool);
	}

	private static void assertClaim(final ResourcePoolSelection<String, String> selected, final String expected) throws Exception {
		final PoolableObject<String> claimed = selected.claim(ClaimOptions.withoutTimeout());
		try {
			assertThat(claimed.getAllocatedObject()).isEqualTo(expected);
		} finally {
			claimed.release();
		}
	}

	private static void await(final CountDownLatch latch) {
		try {
			assertThat(latch.await(5, SECONDS)).isTrue();
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw new AssertionError(interrupted);
		}
	}
}
