package org.bbottema.clusteredobjectpool.core;

import org.bbottema.clusteredobjectpool.core.api.ResourceKey.ResourceClusterAndPoolKey;
import org.bbottema.genericobjectpool.Allocator;
import org.bbottema.genericobjectpool.GenericObjectPool;
import org.bbottema.genericobjectpool.PoolConfig;
import org.bbottema.genericobjectpool.PoolableObject;
import org.bbottema.genericobjectpool.util.Timeout;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResourcePoolsShutdownTest {

	@Test
	void aFailingChangeListenerCannotStrandARetiredRegistration() throws Exception {
		final ResourcePools<String, Boolean> registrations = new ResourcePools<>(new ArrayList<>());
		final GenericObjectPool<Boolean> pool = new GenericObjectPool<>(
				PoolConfig.<Boolean>builder().maxPoolsize(1).build(),
				new Allocator<Boolean>() {
					@Override public Boolean allocate() { return true; }
				});
		final CountDownLatch signalled = new CountDownLatch(1);
		try {
			registrations.register("service", () -> pool, true, null);
			registrations.subscribe(() -> {
				signalled.countDown();
				throw new AssertionError("listener failed during retirement");
			});
			registrations.shutdownPool("service").get(5, TimeUnit.SECONDS);
			assertThat(signalled.getCount()).isZero();
			assertThat(registrations.trackedShuttingDownPoolCount()).isZero();
		} finally {
			pool.shutdown().get(5, TimeUnit.SECONDS);
		}
	}

	@Test
	void retirementCompletesEvenIfTheCallingThreadCannotCreateAHelper() throws Exception {
		final ResourceClusters<String, String, Boolean> clusters = new ResourceClusters<>(ClusterConfig.<String, String, Boolean>builder()
				.defaultExpirationPolicy(value -> false).defaultMaxPoolSize(1)
				.allocatorFactory(key -> new Allocator<Boolean>() {
					@Override public Boolean allocate() { return true; }
				}).build());
		final ResourceClusterAndPoolKey<String, String> key = new ResourceClusterAndPoolKey<>("region", "service");
		final PoolableObject<Boolean> lease = clusters.claimResourceFromPool(key);
		final InheritableThreadLocal<String> local = new InheritableThreadLocal<String>() {
			@Override protected String childValue(final String parent) {
				throw new IllegalStateException("caller cannot create another thread");
			}
		};
		try {
			final Future<Void> first;
			final Future<?> again;
			local.set("fixture");
			try {
				first = clusters.shutdownPool("service");
				again = clusters.shutDown();
			} finally {
				local.remove();
			}
			first.cancel(true);
			assertThat(again.isDone()).isFalse();
			assertThat(clusters.removeEmptyCluster("region")).isFalse();
			lease.release();
			again.get(5, TimeUnit.SECONDS);
			assertThat(clusters.removeEmptyCluster("region")).isTrue();
		} finally {
			lease.invalidate();
			clusters.shutDown().get(5, TimeUnit.SECONDS);
		}
	}

	@Test
	void forgetsRetiredPoolOnlyAfterItsDeallocationFinishes() throws Exception {
		CountDownLatch deallocationStarted = new CountDownLatch(1);
		CountDownLatch allowDeallocationToFinish = new CountDownLatch(1);
		GenericObjectPool<Boolean> objectPool = new GenericObjectPool<>(
				PoolConfig.<Boolean>builder().maxPoolsize(1).build(),
				new Allocator<Boolean>() {
					@NotNull
					@Override
					public Boolean allocate() {
						return true;
					}

					@Override
					public void deallocate(Boolean object) {
						deallocationStarted.countDown();
						try {
							allowDeallocationToFinish.await();
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
						}
					}
				});
		ResourcePools<String, Boolean> pools = new ResourcePools<>(new ArrayList<ResourcePool<String, Boolean>>());
		pools.add(new ResourcePool<>("credential-generation", objectPool));
		PoolableObject<Boolean> lease = pools.claimResource("credential-generation", new Timeout(1, TimeUnit.SECONDS));
		assertThat(pools.retireIfEmpty()).isFalse();

		try {
			Future<Void> shutdown = pools.shutdownPool("credential-generation");
			Future<Void> aggregateShutdown = pools.shutdownPool(null);
			assertThat(pools.trackedShuttingDownPoolCount()).isOne();
			assertThat(aggregateShutdown.isDone()).isFalse();

			lease.release();
			assertThat(deallocationStarted.await(1, TimeUnit.SECONDS)).isTrue();
			assertThat(shutdown.isDone()).isFalse();
			assertThat(pools.retireIfEmpty()).isFalse();

			allowDeallocationToFinish.countDown();
			shutdown.get(1, TimeUnit.SECONDS);
			aggregateShutdown.get(1, TimeUnit.SECONDS);
			assertThat(pools.trackedShuttingDownPoolCount()).isZero();
			assertThat(pools.retireIfEmpty()).isTrue();
			assertThatThrownBy(() -> pools.register("late", () -> {
				throw new AssertionError("Removed clusters must not create another pool");
			}, true, null)).isInstanceOf(IllegalStateException.class).hasMessageContaining("removed");
		} finally {
			allowDeallocationToFinish.countDown();
		}
	}
}
