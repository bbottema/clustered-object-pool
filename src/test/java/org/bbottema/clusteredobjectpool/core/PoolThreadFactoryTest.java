package org.bbottema.clusteredobjectpool.core;

import org.bbottema.clusteredobjectpool.core.api.ResourceKey.ResourceClusterAndPoolKey;
import org.bbottema.genericobjectpool.Allocator;
import org.bbottema.genericobjectpool.PoolableObject;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PoolThreadFactoryTest {
	@Test
	void explicitAndImplicitRegistrationsChooseTheirOwnWorkers() throws Exception {
		final AtomicInteger ordinary = new AtomicInteger();
		final AtomicInteger special = new AtomicInteger();
		final ResourceClusters<String, String, String> clusters = new ResourceClusters<>(config(threads(ordinary)));
		clusters.registerResourceCluster("custom", config(threads(special)));
		clusters.registerResourceCluster("inherited", config(null));
		try {
			clusters.registerResourcePool(key("custom", "first"));
			clusters.registerResourcePool(key("inherited", "second"), entry -> false, 0, 1);
			final PoolableObject<String> fromCustom = clusters.claimResourceFromPool(key("custom", "implicit"));
			fromCustom.release();
			final PoolableObject<String> other = clusters.claimResourceFromPool(key("ordinary", "implicit"));
			other.release();
			assertThat(ordinary).hasValue(4);
			assertThat(special).hasValue(4);
		} finally {
			clusters.shutDown().get(5, SECONDS);
		}
		assertThat(ordinary).hasValue(4);
		assertThat(special).hasValue(4);
	}

	@Test
	void registrationFailureDoesNotPublishAnOrphanAndTheKeyCanBeReused() throws Exception {
		final AtomicInteger attempts = new AtomicInteger();
		final IllegalStateException failure = new IllegalStateException("refused");
		final ResourceClusters<String, String, String> clusters = new ResourceClusters<>(config(action -> {
			if (attempts.incrementAndGet() == 2) {
				throw failure;
			}
			return new Thread(action);
		}));
		final ResourceClusterAndPoolKey<String, String> key = key("same", "key");
		try {
			assertThatThrownBy(() -> clusters.registerResourcePool(key)).isSameAs(failure);
			assertThat(clusters.isPoolRegistered(key)).isFalse();
			clusters.registerResourcePool(key);
			assertThat(clusters.isPoolRegistered(key)).isTrue();
			clusters.claimResourceFromPool(key).release();
		} finally {
			clusters.shutDown().get(5, SECONDS);
		}
		assertThat(attempts).hasValue(4);
	}

	@Test
	void bothAllocationAndDisposalRunOnTheConfiguredWorkers() throws Exception {
		final AtomicInteger created = new AtomicInteger();
		final AtomicReference<String> allocation = new AtomicReference<>();
		final AtomicReference<String> disposal = new AtomicReference<>();
		final CountDownLatch allocated = new CountDownLatch(1);
		final ResourceClusters<String, String, String> clusters = new ResourceClusters<>(ClusterConfig.<String, String, String>builder()
				.threadFactory(threads(created)).defaultCorePoolSize(1).defaultMaxPoolSize(1)
				.defaultExpirationPolicy(value -> false).allocatorFactory(key -> new Allocator<String>() {
					@Override public String allocate() {
						allocation.set(Thread.currentThread().getName());
						allocated.countDown();
						return "connected";
					}
					@Override public void deallocate(final String resource) {
						disposal.set(Thread.currentThread().getName());
					}
				}).build());
		try {
			clusters.registerResourcePool(key("default", "eager"));
			assertThat(allocated.await(5, SECONDS)).isTrue();
			assertThat(allocation.get()).startsWith("configured-");
		} finally {
			clusters.shutDown().get(5, SECONDS);
		}
		assertThat(disposal.get()).startsWith("configured-").isNotEqualTo(allocation.get());
	}

	private static ThreadFactory threads(final AtomicInteger count) {
		return task -> new Thread(task, "configured-" + count.incrementAndGet());
	}

	private static ResourceClusterAndPoolKey<String, String> key(final String cluster, final String pool) {
		return new ResourceClusterAndPoolKey<>(cluster, pool);
	}

	private static ClusterConfig<String, String, String> config(final ThreadFactory factory) {
		return ClusterConfig.<String, String, String>builder().threadFactory(factory)
				.defaultMaxPoolSize(1).defaultExpirationPolicy(value -> false)
				.allocatorFactory(key -> new Allocator<String>() {
					@Override public String allocate() { return key.getPoolKey(); }
				}).build();
	}
}
