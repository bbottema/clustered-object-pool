package org.bbottema.clusteredobjectpool.core;

import org.bbottema.genericobjectpool.AllocationContext;
import org.bbottema.genericobjectpool.CapacitySubscription;
import org.bbottema.genericobjectpool.GenericObjectPool;
import org.bbottema.genericobjectpool.PoolableObject;
import org.bbottema.genericobjectpool.util.Timeout;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.Future;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** One shared registration: its factory runs outside registry locks, and retirement includes late initialization. */
final class ResourcePool<PoolKey, T> {
	private final PoolKey poolKey;
	// Keep only the signal, so a caller holding a retired selection cannot keep the full registry alive.
	private final ResourcePools.SelectionChanges changes;
	// A selection can outlive its owner. The lock has no back-reference to the registry or its settings.
	private final RegistryLock registryLock;
	private Supplier<GenericObjectPool<T>> factory;
	private final Lock initializationLock = new ReentrantLock();
	private final DeferredPoolShutdown shutdown = new DeferredPoolShutdown();
	private volatile GenericObjectPool<T> pool;
	private volatile boolean retired;
	private boolean initializing;
	private boolean disposalStarted;
	private CapacitySubscription subscription;
	// A selection can outlive the cluster. Drop this reference as soon as creation settles or is abandoned.
	private ResourcePools<PoolKey, T> registry;

	boolean hasCapacity() {
		final GenericObjectPool<T> current = pool;
		// Selection may overlap registration. It must not join an allocator factory still running on another thread.
		return !retired && (current == null || current.hasCapacity());
	}

	PoolableObject<T> claimIfAvailable(final AllocationContext context) throws InterruptedException {
		final GenericObjectPool<T> initialized = initialize(context);
		if (initialized == null) {
			return null;
		}
		return context == null ? initialized.claimIfAvailable() : initialized.claimIfAvailable(context);
	}

	ResourcePool(final PoolKey poolKey, final GenericObjectPool<T> pool) {
		this(poolKey, null, null);
		this.pool = pool;
	}

	ResourcePool(final PoolKey poolKey, final Supplier<GenericObjectPool<T>> factory, final ResourcePools<PoolKey, T> registry) {
		this.poolKey = poolKey;
		changes = registry == null ? new ResourcePools.SelectionChanges() : registry.changes;
		this.registryLock = registry == null ? new RegistryLock() : registry.registryLock;
		this.factory = factory;
		this.registry = registry;
	}

	PoolKey getPoolKey() {
		return poolKey;
	}

	boolean isRetired() {
		return retired;
	}

	GenericObjectPool<T> initialize(final AllocationContext context) throws InterruptedException {
		registryLock.requireIndependentChange();
		if (!ClaimBudget.acquire(initializationLock, context)) {
			return null;
		}
		ResourcePools<PoolKey, T> initializingFor = null;
		GenericObjectPool<T> created = null;
		boolean dispose = false;
		try {
			if (!ClaimBudget.active(context)) {
				return null;
			}
			final Supplier<GenericObjectPool<T>> create;
			synchronized (this) {
				initializingFor = beginInitialization();
				if (initializingFor == null) {
					return pool;
				}
				// The creator alone needs these references. A selection can outlive the entire registry.
				create = factory;
				factory = null;
				registry = null;
			}
			try {
				created = create.get();
				return created;
			} finally {
				dispose = finishInitialization(created, initializingFor);
			}
		} finally {
			initializationLock.unlock();
			if (dispose) {
				// Both completion and removal can re-enter the registry. Never hold the initializer lock here.
				clearPool();
				if (created == null && initializingFor != null) {
					initializingFor.removeFailedRegistration(this);
				}
			}
		}
	}

	private ResourcePools<PoolKey, T> beginInitialization() {
		if (retired) {
			throw new IllegalStateException("Pool retired during registration: " + poolKey);
		}
		// The lock serializes threads, but a factory can call back on the very same thread.
		if (initializing) {
			throw new IllegalStateException("A pool factory cannot claim from the same pool while creating it");
		}
		if (pool != null) {
			return null;
		}
		initializing = true;
		return registry;
	}

	private synchronized boolean finishInitialization(final GenericObjectPool<T> created, final ResourcePools<PoolKey, T> owner) {
		if (created == null) {
			retired = true;
		} else if (!retired) {
			// A selected caller may be the first to initialize after the publisher cancelled.
			subscription = created.onCapacityAvailable(owner::signalChange);
		}
		pool = created;
		initializing = false;
		return retired;
	}

	synchronized Future<Void> markRetired() {
		factory = null;
		registry = null;
		if (subscription != null) {
			subscription.close();
			subscription = null;
		}
		retired = true;
		return shutdown;
	}

	void clearPool() {
		synchronized (this) {
			if (initializing || disposalStarted) {
				return;
			}
			disposalStarted = true;
		}
		shutdown.awaitDisposal(pool == null ? CompletableFuture.completedFuture(null) : pool.shutdown());
	}

	Optional<PoolableObject<T>> tryClaim(final AllocationContext context) throws InterruptedException, TimeoutException {
		final GenericObjectPool<T> initialized = initialize(context);
		if (initialized == null) {
			throw new TimeoutException("The budget expired while opening the selected pool.");
		}
		return initialized.tryClaimWithContext(context);
	}

	boolean awaitCapacity(final AllocationContext context) throws InterruptedException {
		while (ClaimBudget.active(context)) {
			// A return during inspection must also release the waiter we are about to install.
			final long revision = changes.revision();
			if (hasCapacity()) {
				return true;
			}
			if (retired) {
				throw new IllegalStateException("The selected pool was retired while waiting for capacity.");
			}
			if (!context.isCapacityWaitAllowed() || !changes.awaitChange(revision, context)) {
				return false;
			}
		}
		return false;
	}

	PoolableObject<T> claim(final Timeout timeout) throws InterruptedException {
		return initialize(null).claim(timeout);
	}

	PoolableObject<T> claim(final AllocationContext context) throws InterruptedException {
		final GenericObjectPool<T> initialized = initialize(context);
		return initialized == null || !ClaimBudget.active(context) ? null : initialized.claimWithContext(context);
	}

	PoolableObject<T> claimMatching(final Predicate<PoolableObject<T>> predicate, final Timeout timeout) throws InterruptedException {
		// Matching must not cause a not-yet-initialized registration to allocate.
		final GenericObjectPool<T> initialized = pool;
		return initialized == null ? null : initialized.claimMatching(predicate, timeout);
	}

	PoolableObject<T> claimMatching(final Predicate<PoolableObject<T>> predicate, final AllocationContext context) throws InterruptedException {
		final GenericObjectPool<T> initialized = pool;
		return initialized == null || !ClaimBudget.active(context) ? null : initialized.claimMatchingWithContext(predicate, context);
	}

	int currentlyAllocated() {
		final GenericObjectPool<T> initialized = pool;
		return initialized == null ? 0 : initialized.getCurrentlyAllocated();
	}
}
