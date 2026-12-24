package org.bbottema.clusteredobjectpool.core;

import lombok.SneakyThrows;
import org.bbottema.clusteredobjectpool.core.api.ResourceKey.ResourceClusterAndPoolKey;
import org.bbottema.genericobjectpool.Allocator;
import org.bbottema.genericobjectpool.CapacitySubscription;
import org.bbottema.genericobjectpool.ClaimControl;
import org.bbottema.genericobjectpool.ClaimOptions;
import org.bbottema.genericobjectpool.PoolableObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

class RegistrationOwnershipTest {
	private static final String REGION = "region";
	private final AtomicInteger disposed = new AtomicInteger();
	private final AtomicInteger workers = new AtomicInteger();
	private final AtomicBoolean refuseWorker = new AtomicBoolean();
	private Runnable duringCreation = () -> { };

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void recursionCannotCreateASecondOwnerEvenDuringRetirement(final boolean retire) throws Exception {
		final ResourceClusters<String, Object, Integer> clusters = clusters();
		final ResourceClusterAndPoolKey<String, Object> key = new ResourceClusterAndPoolKey<>(REGION, "service");
		final AtomicReference<Throwable> nested = new AtomicReference<>();
		final AtomicReference<Future<?>> retirement = new AtomicReference<>();
		duringCreation = () -> {
			duringCreation = () -> { };
			nested.set(catchThrowable(() -> clusters.claimResourceFromPool(key).release()));
			if (retire) {
				retirement.set(clusters.shutDown());
				assertThat(retirement.get().isDone()).isFalse();
				assertThat(clusters.removeEmptyCluster(REGION)).isFalse();
			}
		};
		try {
			clusters.registerResourcePool(key);
			if (retire) {
				retirement.get().get(3, SECONDS);
			} else {
				clusters.claimResourceFromPool(key).release();
			}
			assertThat(nested.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("same pool");
			assertThat(workers).hasValue(2);
		} finally {
			clusters.shutDown().get(3, SECONDS);
		}
		assertThat(disposed).hasValue(retire ? 0 : 1);
		assertThat(clusters.removeEmptyCluster(REGION)).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = {"remove", "implicit", "shutdown", "equals"})
	void aKeyCannotChangeTheRegistryDuringLookupOrInsertion(final String action) throws Exception {
		final ResourceClusters<String, Object, Integer> clusters = clusters();
		final AtomicReference<Throwable> nested = new AtomicReference<>();
		final AtomicBoolean once = new AtomicBoolean();
		final Object key = new Object() {
			private void reenter() {
				if (once.compareAndSet(false, true)) {
					nested.set(catchThrowable(() -> {
						if ("remove".equals(action)) {
							clusters.removeEmptyCluster(REGION);
						} else if ("implicit".equals(action)) {
							clusters.claimResourceFromPool(new ResourceClusterAndPoolKey<>(REGION, this)).release();
						} else {
							clusters.shutDown();
						}
					}));
				}
			}

			@Override public int hashCode() {
				if (!"equals".equals(action)) { reenter(); }
				return 17;
			}

			@Override public boolean equals(final Object other) {
				if ("equals".equals(action)) { reenter(); }
				return this == other;
			}
		};
		final ResourceClusterAndPoolKey<String, Object> address = new ResourceClusterAndPoolKey<>(REGION, key);
		try {
			if ("equals".equals(action)) {
				clusters.registerResourcePool(new ResourceClusterAndPoolKey<>(REGION, 17));
			}
			clusters.claimResourceFromPool(address).release();
			assertThat(nested.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("key");
			assertThat(clusters.isPoolRegistered(address)).isTrue();
		} finally {
			clusters.shutDown().get(3, SECONDS);
		}
		assertThat(disposed).hasValue(1);
		assertThat(clusters.removeEmptyCluster(REGION)).isTrue();
	}

	@Test
	void anUncaughtKeyFailureLeavesTheRegistryUsable() throws Exception {
		final ResourceClusters<String, Object, Integer> clusters = clusters();
		final Object key = new Object() {
			@Override public int hashCode() {
				clusters.shutDown();
				return 17;
			}
		};
		try {
			assertThatThrownBy(() -> clusters.registerResourcePool(new ResourceClusterAndPoolKey<>(REGION, key)))
					.isInstanceOf(IllegalStateException.class).hasMessageContaining("key");
			assertThat(workers).hasValue(0);
			clusters.registerResourcePool(new ResourceClusterAndPoolKey<>(REGION, "good"));
			assertThat(workers).hasValue(2);
		} finally {
			clusters.shutDown().get(3, SECONDS);
		}
	}

	@Test
	void aKeyCanReadAnExistingMemberWhileRemovalWaitsForPublication() throws Exception {
		final ResourceClusters<String, Object, Integer> clusters = clusters();
		final ResourceClusterAndPoolKey<String, Object> existing = new ResourceClusterAndPoolKey<>(REGION, "live");
		final CountDownLatch removing = new CountDownLatch(1);
		final AtomicReference<Thread> remover = new AtomicReference<>();
		final AtomicReference<Future<Boolean>> removal = new AtomicReference<>();
		final AtomicReference<ResourcePoolSelection<Object, Integer>> nested = new AtomicReference<>();
		final AtomicBoolean once = new AtomicBoolean();
		final ExecutorService worker = Executors.newSingleThreadExecutor();
		final Object key = new Object() {
			@Override @SneakyThrows public int hashCode() {
				if (once.compareAndSet(false, true)) {
					removal.set(worker.submit(() -> {
						remover.set(Thread.currentThread());
						removing.countDown();
						return clusters.removeEmptyCluster(REGION);
					}));
					assertThat(removing.await(2, SECONDS)).isTrue();
					final long end = System.nanoTime() + SECONDS.toNanos(2);
					while (remover.get().getState() != Thread.State.WAITING && System.nanoTime() < end) {
						Thread.yield();
					}
					assertThat(remover.get().getState()).isEqualTo(Thread.State.WAITING);
					// The deadline bounds the old lock inversion. An untimed lookup would wait forever.
					nested.set(clusters.selectPool(existing, ClaimOptions.withTimeout(500, java.util.concurrent.TimeUnit.MILLISECONDS)));
				}
				return 17;
			}
		};
		try {
			clusters.registerResourcePool(existing);
			clusters.registerResourcePool(new ResourceClusterAndPoolKey<>(REGION, key));
			assertThat(removal.get().get(2, SECONDS)).isFalse();
			assertThat(nested.get()).isNotNull();
			assertThat(nested.get().getPoolKey()).isEqualTo("live");
		} finally {
			worker.shutdownNow();
			clusters.shutDown().get(3, SECONDS);
			assertThat(worker.awaitTermination(2, SECONDS)).isTrue();
		}
	}

	@Test
	void aKeyCannotStartAnUnfinishedRegistrationOrRotateTheStrategy() throws Exception {
		final ResourceClusters<String, Object, Integer> clusters = clusters();
		final AtomicReference<Throwable> selection = new AtomicReference<>();
		final AtomicReference<Throwable> claim = new AtomicReference<>();
		try {
			final ResourcePoolSelection<Object, Integer> unfinished = cancelPublishingCaller(clusters);
			final Object key = new Object() {
				@Override public int hashCode() {
					selection.set(catchThrowable(() -> clusters.selectPoolFromCluster(REGION)));
					claim.set(catchThrowable(() -> unfinished.claim().release()));
					return 109;
				}
			};
			clusters.registerResourcePool(new ResourceClusterAndPoolKey<>(REGION, key));
			assertThat(selection.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("key");
			assertThat(claim.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("key");
			assertThat(workers).hasValue(2);
			unfinished.claim().release();
			assertThat(workers).hasValue(4);
		} finally {
			clusters.shutDown().get(3, SECONDS);
		}
	}

	@Test
	void aKeyCanReadItsOwnRegistryAndChangeAnIndependentOne() throws Exception {
		final ResourceClusters<String, Object, Integer> clusters = clusters();
		final ResourceClusters<String, Object, Integer> other = clusters();
		final AtomicBoolean observed = new AtomicBoolean();
		final Object key = new Object() {
			@Override public int hashCode() {
				if (observed.compareAndSet(false, true)) {
					assertThat(clusters.isPoolRegistered(new ResourceClusterAndPoolKey<>(REGION, "absent"))).isFalse();
					other.registerResourcePool(new ResourceClusterAndPoolKey<>(REGION, "independent"));
				}
				return 17;
			}
		};
		try {
			clusters.registerResourcePool(new ResourceClusterAndPoolKey<>(REGION, key));
			assertThat(observed).isTrue();
			assertThat(workers).hasValue(4);
		} finally {
			clusters.shutDown().get(3, SECONDS);
			other.shutDown().get(3, SECONDS);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"explicit", "implicit", "cancelled"})
	void aRetainedSelectionReleasesItsRegistryAndCreationFunction(final String mode) throws Exception {
		final ResourceClusters<String, Object, Integer> clusters = clusters();
		final ResourceClusterAndPoolKey<String, Object> key = new ResourceClusterAndPoolKey<>(REGION, "service");
		final ResourcePoolSelection<Object, Integer> selected;
		try {
			if ("cancelled".equals(mode)) {
				selected = cancelPublishingCaller(clusters);
				assertThat(selected).extracting("pool.factory").isNotNull();
			} else {
				if ("explicit".equals(mode)) {
					clusters.registerResourcePool(key);
				} else {
					clusters.claimResourceFromPool(key).release();
				}
				selected = clusters.selectPool(key);
				assertThat(selected).extracting("pool.factory").isNull();
			}
		} finally {
			clusters.shutDown().get(3, SECONDS);
		}
		assertThat(clusters.removeEmptyCluster(REGION)).isTrue();
		assertThat(selected).extracting("pool.registry", "pool.factory").containsOnlyNulls();
		assertThatThrownBy(selected::claim).isInstanceOf(IllegalStateException.class);
	}

	@Test
	void aSelectedClaimStillPublishesAnOpeningAfterTheOriginalCallerCancels() throws Exception {
		final ResourceClusters<String, Object, Integer> clusters = clusters();
		try {
			final ResourcePoolSelection<Object, Integer> selected = cancelPublishingCaller(clusters);
			final PoolableObject<Integer> lease = selected.claim();
			final CountDownLatch opening = new CountDownLatch(1);
			try (CapacitySubscription ignored = clusters.onCapacityChange(REGION, opening::countDown)) {
				assertThat(clusters.hasCapacity(REGION)).isFalse();
				lease.release();
				assertThat(opening.await(2, SECONDS)).isTrue();
				assertThat(clusters.hasCapacity(REGION)).isTrue();
			}
		} finally {
			clusters.shutDown().get(3, SECONDS);
		}
	}

	@Test
	void failedLateCreationLetsTheKeyBeRegisteredAgain() throws Exception {
		final ResourceClusters<String, Object, Integer> clusters = clusters();
		try {
			final ResourcePoolSelection<Object, Integer> selected = cancelPublishingCaller(clusters);
			final ResourceClusterAndPoolKey<String, Object> key = new ResourceClusterAndPoolKey<>(REGION, selected.getPoolKey());
			refuseWorker.set(true);
			assertThatThrownBy(selected::claim).isInstanceOf(IllegalStateException.class).hasMessage("creation failed");
			assertThat(selected.isCurrent()).isFalse();
			assertThat(clusters.isPoolRegistered(key)).isFalse();
			clusters.registerResourcePool(key);
			assertThat(clusters.selectPool(key).isCurrent()).isTrue();
			assertThatThrownBy(selected::claim).isInstanceOf(IllegalStateException.class);
			assertThat(clusters.isPoolRegistered(key)).isTrue();
		} finally {
			clusters.shutDown().get(3, SECONDS);
		}
	}

	@Test
	void checkedListenerFailureCannotPreventDisposalOrTheNextSignal() throws Exception {
		final ResourceClusters<String, Object, Integer> clusters = clusters();
		final ResourceClusterAndPoolKey<String, Object> key = new ResourceClusterAndPoolKey<>(REGION, "service");
		clusters.claimResourceFromPool(key).release();
		final AtomicInteger changes = new AtomicInteger();
		clusters.onCapacityChange(REGION, this::throwChecked);
		clusters.onCapacityChange(REGION, changes::incrementAndGet);
		clusters.shutDown().get(3, SECONDS);
		assertThat(disposed).hasValue(1);
		assertThat(changes.get()).isPositive();
	}

	@SneakyThrows
	private void throwChecked() {
		throw new IOException("listener failed");
	}

	private ResourcePoolSelection<Object, Integer> cancelPublishingCaller(final ResourceClusters<String, Object, Integer> clusters)
			throws InterruptedException {
		final ClaimControl stop = new ClaimControl();
		// Pin cancellation between the registry's check and the initializer's check without a sleep or private field.
		final Object key = new Object() {
			@Override public int hashCode() {
				stop.requestCancellation();
				return 17;
			}
		};
		assertThatThrownBy(() -> clusters.claimResourceFromPool(new ResourceClusterAndPoolKey<>(REGION, key),
				ClaimOptions.withoutTimeout().withClaimControl(stop))).isInstanceOf(CancellationException.class);
		assertThat(workers).hasValue(0);
		return clusters.selectPoolFromCluster(REGION);
	}

	private ResourceClusters<String, Object, Integer> clusters() {
		return new ResourceClusters<>(ClusterConfig.<String, Object, Integer>builder()
				.defaultExpirationPolicy(resource -> false).defaultMaxPoolSize(1)
				.threadFactory(task -> {
					if (refuseWorker.getAndSet(false)) { throw new IllegalStateException("creation failed"); }
					duringCreation.run();
					final Thread worker = new Thread(task, "registration-" + workers.incrementAndGet());
					worker.setDaemon(true);
					return worker;
				})
				.allocatorFactory(key -> new Allocator<Integer>() {
					@Override public Integer allocate() { return 1; }
					@Override public void deallocate(final Integer resource) { disposed.incrementAndGet(); }
				}).build());
	}
}
