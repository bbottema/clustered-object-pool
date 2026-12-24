package org.bbottema.clusteredobjectpool.core;

import org.bbottema.clusteredobjectpool.core.api.LoadBalancingStrategy;
import org.bbottema.clusteredobjectpool.util.CompositeFuturesAsFutureTask;
import org.bbottema.genericobjectpool.AllocationContext;
import org.bbottema.genericobjectpool.GenericObjectPool;
import org.bbottema.genericobjectpool.PoolableObject;
import org.bbottema.genericobjectpool.util.Timeout;

import org.bbottema.genericobjectpool.CapacitySubscription;
import org.bbottema.genericobjectpool.CancellationRegistration;

import java.util.Collections;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicLong;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Registry bookkeeping stays independent of serialized load-balancing callbacks and per-pool initialization. */
final class ResourcePools<PoolKey, T> {
	final RegistryLock registryLock;
	private final Lock selectionLock;
	private final Supplier<Collection<ResourcePool<PoolKey, T>>> collectionFactory;
	private volatile Collection<ResourcePool<PoolKey, T>> clusterCollection;
	private final Map<PoolKey, ResourcePool<PoolKey, T>> pools = new LinkedHashMap<>();
	private final Map<ResourcePool<PoolKey, T>, Future<Void>> poolsShuttingDown = new ConcurrentHashMap<>();
	private boolean retired;
	private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
	final SelectionChanges changes = new SelectionChanges();

	CapacitySubscription subscribe(final Runnable listener) {
		final Runnable registration = listener::run;
		listeners.add(registration);
		return () -> listeners.remove(registration);
	}

	void signalChange() {
		changes.run();
		for (final Runnable listener : listeners) {
			try {
				listener.run();
			} catch (ThreadDeath | VirtualMachineError fatal) {
				throw fatal;
			} catch (Throwable failure) {
				// A listener cannot take over the retiring caller's duty to start pool cleanup.
				org.slf4j.LoggerFactory.getLogger(ResourcePools.class).warn("A cluster capacity listener failed ({})", failure.getClass().getName());
			}
		}
	}

	Runnable eligibilitySignal() {
		return changes;
	}

	/**
	 * An application may retain the signal after retiring its cluster or run it under its own lock.
	 * Keep the signal independent of pools, configuration and application callbacks.
	 */
	static final class SelectionChanges implements Runnable {
		private final AtomicLong revision = new AtomicLong();
		private final CopyOnWriteArrayList<CountDownLatch> waiters = new CopyOnWriteArrayList<>();

		long revision() {
			return revision.get();
		}

		boolean awaitChange(final long observedRevision, final AllocationContext context) throws InterruptedException {
			final CountDownLatch changed = new CountDownLatch(1);
			// A short-lived context keeps retired cancellation handlers off the caller's ongoing claim.
			final AllocationContext wait = context.limitedTo(org.bbottema.genericobjectpool.util.ForeverTimeout.WAIT_FOREVER);
			waiters.add(changed);
			try (CancellationRegistration stop = wait.onCancellation(changed::countDown)) {
				// A return or eligibility change between inspection and subscription also requires a fresh selection.
				if (revision() != observedRevision) {
					return ClaimBudget.active(context);
				}
				context.capacityWaitStarted();
				final boolean signalled = changed.await(context.getRemainingTime(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS);
				return ClaimBudget.active(context) && signalled;
			} finally {
				waiters.remove(changed);
			}
		}

		@Override
		public void run() {
			revision.incrementAndGet();
			for (final CountDownLatch waiter : waiters) {
				waiter.countDown();
			}
		}
	}

	boolean hasCapacity(final Predicate<PoolKey> eligible) {
		for (final ResourcePool<PoolKey, T> pool : snapshot()) {
			if (pool.hasCapacity() && eligible.test(pool.getPoolKey())) {
				return true;
			}
		}
		return false;
	}

	ResourcePools(final Collection<ResourcePool<PoolKey, T>> collection) {
		this(() -> collection, new ReentrantLock(), new RegistryLock());
		clusterCollection = collection;
		for (final ResourcePool<PoolKey, T> pool : collection) {
			pools.put(pool.getPoolKey(), pool);
		}
	}

	ResourcePools(final Supplier<Collection<ResourcePool<PoolKey, T>>> collectionFactory, final Lock selectionLock, final RegistryLock registryLock) {
		this.registryLock = registryLock;
		this.collectionFactory = collectionFactory;
		this.selectionLock = selectionLock;
	}

	boolean prepareSelection(final AllocationContext context) throws InterruptedException {
		if (clusterCollection != null) {
			return ClaimBudget.active(context);
		}
		if (!ClaimBudget.acquire(selectionLock, context)) {
			return false;
		}
		try {
			if (!ClaimBudget.active(context)) {
				return false;
			}
			if (clusterCollection == null) {
				clusterCollection = collectionFactory.get();
			}
			return ClaimBudget.active(context);
		} finally {
			selectionLock.unlock();
		}
	}

	// The legacy zero timeout forbids waiting for a place but still allows ordinary preparation.
	PoolableObject<T> claimImmediately(
			final LoadBalancingStrategy<ResourcePool<PoolKey, T>, Collection<ResourcePool<PoolKey, T>>> strategy) throws InterruptedException {
		final List<ResourcePool<PoolKey, T>> choices = selectReady(strategy, null, false, key -> true);
		return choices == null ? null : choices.get(0).claimIfAvailable(null);
	}

	ResourcePool<PoolKey, T> cycle(final LoadBalancingStrategy<ResourcePool<PoolKey, T>, Collection<ResourcePool<PoolKey, T>>> strategy,
			final AllocationContext context) throws InterruptedException {
		return cycle(strategy, context, key -> true);
	}

	ResourcePool<PoolKey, T> cycle(final LoadBalancingStrategy<ResourcePool<PoolKey, T>, Collection<ResourcePool<PoolKey, T>>> strategy,
			final AllocationContext context, final Predicate<PoolKey> eligible) throws InterruptedException {
		final List<ResourcePool<PoolKey, T>> result = select(strategy, context, false, eligible);
		if (result != null && result.isEmpty()) {
			throw new IllegalStateException("No eligible pool in this cluster");
		}
		return result == null ? null : result.get(0);
	}

	private List<ResourcePool<PoolKey, T>> select(
			final LoadBalancingStrategy<ResourcePool<PoolKey, T>, Collection<ResourcePool<PoolKey, T>>> strategy,
			final AllocationContext context, final boolean includeAlternatives, final Predicate<PoolKey> eligible) throws InterruptedException {
		while (ClaimBudget.active(context)) {
			final long revision = changes.revision();
			final List<ResourcePool<PoolKey, T>> selection = selectReady(strategy, context, includeAlternatives, eligible);
			if (selection != null || !ClaimBudget.active(context)) {
				return selection;
			}
			if (!awaitAvailability(revision, context)) {
				return null;
			}
		}
		return null;
	}

	private boolean awaitAvailability(final long revision, final AllocationContext context) throws InterruptedException {
		return context.isCapacityWaitAllowed() && changes.awaitChange(revision, context);
	}

	List<ResourcePool<PoolKey, T>> selectReady(
			final LoadBalancingStrategy<ResourcePool<PoolKey, T>, Collection<ResourcePool<PoolKey, T>>> strategy,
			final AllocationContext context, final boolean includeAlternatives, final Predicate<PoolKey> eligible) throws InterruptedException {
		if (!prepareSelection(context) || !ClaimBudget.acquire(selectionLock, context)) {
			return null;
		}
		try {
			final List<ResourcePool<PoolKey, T>> registered = snapshot(context);
			if (registered == null || !ClaimBudget.active(context)) {
				return null;
			}
			reconcileSelection(registered);
			if (clusterCollection.isEmpty()) {
				throw new IllegalStateException("Cluster contains no pools to draw from");
			}
			final List<ResourcePool<PoolKey, T>> members = new ArrayList<>(clusterCollection);
			final List<ResourcePool<PoolKey, T>> ready = new ArrayList<>();
			boolean anyEligible = false;
			for (final ResourcePool<PoolKey, T> pool : members) {
				if (eligible.test(pool.getPoolKey())) {
					anyEligible = true;
					if (pool.hasCapacity()) {
						ready.add(pool);
					}
				}
			}
			// A cancellation during the last predicate still wins when every member was excluded.
			if (!ClaimBudget.active(context)) {
				return null;
			}
			if (!anyEligible) {
				// Let recovery policy account for every skipped registration without waiting or rotating.
				return includeAlternatives ? members : Collections.emptyList();
			}
			if (ready.isEmpty()) {
				return null;
			}
			final ResourcePool<PoolKey, T> first = chooseAvailable(strategy, members, ready);
			return includeAlternatives ? orderCapturedCandidates(strategy, context, members, first) : Collections.singletonList(first);
		} finally {
			selectionLock.unlock();
		}
	}

	private ResourcePool<PoolKey, T> chooseAvailable(
			final LoadBalancingStrategy<ResourcePool<PoolKey, T>, Collection<ResourcePool<PoolKey, T>>> strategy,
			final List<ResourcePool<PoolKey, T>> members, final List<ResourcePool<PoolKey, T>> ready) {
		final boolean allReady = members.size() == ready.size();
		final Collection<ResourcePool<PoolKey, T>> available = allReady ? clusterCollection : privateCandidateCollection(strategy, ready);
		final ResourcePool<PoolKey, T> next = strategy.cycleAvailable(Collections.unmodifiableList(members), available);
		if (!ready.contains(next)) {
			throw new IllegalStateException("The load balancer must choose an available member");
		}
		if (!allReady) {
			// Preserve the strategy's rotation among the available members. Busy members keep their positions.
			reconcileRemainingCandidates(available, ready);
			final Iterator<ResourcePool<PoolKey, T>> order = available.iterator();
			clusterCollection.clear();
			for (final ResourcePool<PoolKey, T> member : members) {
				clusterCollection.add(ready.contains(member) ? order.next() : member);
			}
		}
		return next;
	}

	private void reconcileSelection(final List<ResourcePool<PoolKey, T>> registered) {
		clusterCollection.removeIf(pool -> !registered.contains(pool));
		for (final ResourcePool<PoolKey, T> pool : registered) {
			if (!clusterCollection.contains(pool)) {
				clusterCollection.add(pool);
			}
		}
	}

	/** Advances the shared strategy once, then orders a private remainder while excluding every already selected registration. */
	List<ResourcePool<PoolKey, T>> candidates(
			final LoadBalancingStrategy<ResourcePool<PoolKey, T>, Collection<ResourcePool<PoolKey, T>>> strategy,
			final AllocationContext context, final Predicate<PoolKey> eligible) throws InterruptedException {
		return select(strategy, context, true, eligible);
	}

	private List<ResourcePool<PoolKey, T>> orderCapturedCandidates(
			final LoadBalancingStrategy<ResourcePool<PoolKey, T>, Collection<ResourcePool<PoolKey, T>>> strategy,
			final AllocationContext context, final List<ResourcePool<PoolKey, T>> captured, final ResourcePool<PoolKey, T> first)
			throws InterruptedException {
		if (!captured.remove(first)) {
			throw new IllegalStateException("The load-balancing strategy selected a pool outside the supplied collection");
		}
		final List<ResourcePool<PoolKey, T>> ordered = new ArrayList<>();
		ordered.add(first);
		final Collection<ResourcePool<PoolKey, T>> remaining = privateCandidateCollection(strategy, captured);
		while (!captured.isEmpty()) {
			if (!ClaimBudget.active(context)) {
				return null;
			}
			final ResourcePool<PoolKey, T> next = strategy.cycle(remaining);
			if (!captured.remove(next)) {
				throw new IllegalStateException("The load-balancing strategy selected an already visited or unknown pool");
			}
			ordered.add(next);
			reconcileRemainingCandidates(remaining, captured);
		}
		// Stable partition of the private alternatives. Busy registrations stay in the captured group.
		final List<ResourcePool<PoolKey, T>> busy = new ArrayList<>();
		final Iterator<ResourcePool<PoolKey, T>> alternatives = ordered.listIterator(1);
		while (alternatives.hasNext()) {
			final ResourcePool<PoolKey, T> candidate = alternatives.next();
			if (!candidate.hasCapacity()) {
				busy.add(candidate);
				alternatives.remove();
			}
		}
		ordered.addAll(busy);
		return ordered;
	}

	private Collection<ResourcePool<PoolKey, T>> privateCandidateCollection(
			final LoadBalancingStrategy<ResourcePool<PoolKey, T>, Collection<ResourcePool<PoolKey, T>>> strategy,
			final List<ResourcePool<PoolKey, T>> captured) {
		final Collection<ResourcePool<PoolKey, T>> remaining = strategy.createCollectionForCycling();
		if (remaining == clusterCollection || !remaining.isEmpty()) {
			throw new IllegalStateException("Candidate traversal needs createCollectionForCycling() to return a new, empty collection");
		}
		remaining.addAll(captured);
		return remaining;
	}

	private void reconcileRemainingCandidates(final Collection<ResourcePool<PoolKey, T>> remaining, final List<ResourcePool<PoolKey, T>> captured) {
		// A strategy may rotate or remove its selection; reconstruct only the still-eligible registrations.
		remaining.retainAll(captured);
		for (ResourcePool<PoolKey, T> candidate : captured) {
			if (!remaining.contains(candidate)) {
				remaining.add(candidate);
			}
		}
	}

	ResourcePool<PoolKey, T> register(final PoolKey key, final Supplier<GenericObjectPool<T>> factory,
			final boolean failIfExists, final AllocationContext context) throws InterruptedException {
		registryLock.requireIndependentChange();
		if (!ClaimBudget.acquire(registryLock, context)) {
			return null;
		}
		final ResourcePool<PoolKey, T> registration;
		final boolean added;
		try {
			if (!ClaimBudget.active(context)) {
				return null;
			}
			if (retired) {
				throw new IllegalStateException("This cluster was removed; register the pool again through the cluster registry");
			}
			final ResourcePool<PoolKey, T> existing = pools.get(key);
			if (existing != null && failIfExists) {
				throw new IllegalArgumentException("Pool already exists for " + key);
			}
			added = existing == null;
			registration = added ? new ResourcePool<>(key, factory, this) : existing;
			if (added) {
				pools.put(key, registration);
			}
		} finally {
			registryLock.unlock();
		}
		try {
			registration.initialize(context);
			return registration;
		} finally {
			if (added && !registration.isRetired()) {
				signalChange();
			}
		}
	}

	void removeFailedRegistration(final ResourcePool<PoolKey, T> registration) {
		final boolean removed;
		registryLock.lock();
		try {
			// Remove by identity. This also avoids invoking a key again while unwinding a factory failure.
			removed = pools.values().remove(registration);
		} finally {
			registryLock.unlock();
		}
		if (removed) {
			signalChange();
		}
	}

	Future<Void> shutdownPool(final PoolKey key) {
		registryLock.requireIndependentChange();
		final List<Future<Void>> completions = new ArrayList<>();
		final List<ResourcePool<PoolKey, T>> retiring = new ArrayList<>();
		final List<ResourcePool<PoolKey, T>> newlyRetired = new ArrayList<>();
		registryLock.lock();
		try {
			for (final Map.Entry<ResourcePool<PoolKey, T>, Future<Void>> entry : poolsShuttingDown.entrySet()) {
				if (key == null || entry.getKey().getPoolKey().equals(key)) {
					retiring.add(entry.getKey());
					completions.add(entry.getValue());
				}
			}
			for (final ResourcePool<PoolKey, T> pool : pools.values()) {
				if (key == null || pool.getPoolKey().equals(key)) {
					newlyRetired.add(pool);
				}
			}
			for (final ResourcePool<PoolKey, T> pool : newlyRetired) {
				final Future<Void> completion = pool.markRetired();
				poolsShuttingDown.put(pool, completion);
				completions.add(completion);
				retiring.add(pool);
			}
			pools.values().removeIf(ResourcePool::isRetired);
		} finally {
			registryLock.unlock();
		}
		if (!newlyRetired.isEmpty()) {
			signalChange();
		}
		// Generic shutdown may wait for its own bookkeeping; never hold the cluster registry across that boundary.
		for (final ResourcePool<PoolKey, T> pool : newlyRetired) {
			pool.clearPool();
		}
		return CompositeFuturesAsFutureTask.ofFutures(completions, () -> forgetRetiredPools(retiring));
	}

	private void forgetRetiredPools(final List<ResourcePool<PoolKey, T>> retiring) {
		// Every waiter can finish this bookkeeping, even when the first caller cancelled its view.
		for (final ResourcePool<PoolKey, T> pool : retiring) {
			poolsShuttingDown.remove(pool);
		}
		// A previous shutdown may have raced a strategy callback. Even an empty repeat can now
		// forget retired identities without waiting for the registry or touching a replacement.
		if (selectionLock.tryLock()) {
			try {
				if (clusterCollection != null) {
					clusterCollection.removeIf(ResourcePool::isRetired);
				}
			} finally {
				selectionLock.unlock();
			}
		}
	}

	int trackedShuttingDownPoolCount() {
		return poolsShuttingDown.size();
	}

	/** Fences callers that captured this registry before removal, without interfering with active pools or pending disposal. */
	boolean retireIfEmpty() {
		registryLock.lock();
		try {
			if (!pools.isEmpty() || !poolsShuttingDown.isEmpty()) {
				return false;
			}
			retired = true;
			return true;
		} finally {
			registryLock.unlock();
		}
	}

	boolean containsPool(final PoolKey key) {
		return findResourcePool(key) != null;
	}

	void add(final ResourcePool<PoolKey, T> pool) {
		registryLock.requireIndependentChange();
		registryLock.lock();
		try {
			pools.put(pool.getPoolKey(), pool);
		} finally {
			registryLock.unlock();
		}
	}

	PoolableObject<T> claimResource(final PoolKey key, final Timeout timeout) throws InterruptedException {
		final ResourcePool<PoolKey, T> pool = findResourcePool(key);
		if (pool == null) {
			throw new IllegalArgumentException("Couldn't find resource pool with key: " + key);
		}
		return pool.claim(timeout);
	}

	PoolableObject<T> claimMatchingResource(final PoolKey key, final Predicate<PoolableObject<T>> predicate, final Timeout timeout)
			throws InterruptedException {
		final ResourcePool<PoolKey, T> pool = findResourcePool(key);
		return pool == null ? null : pool.claimMatching(predicate, timeout);
	}

	PoolableObject<T> claimMatchingResource(final PoolKey key, final Predicate<PoolableObject<T>> predicate, final AllocationContext context)
			throws InterruptedException {
		if (!ClaimBudget.acquire(registryLock, context)) {
			return null;
		}
		final ResourcePool<PoolKey, T> pool;
		try {
			pool = pools.get(key);
		} finally {
			registryLock.unlock();
		}
		return pool == null ? null : pool.claimMatching(predicate, context);
	}

	private ResourcePool<PoolKey, T> findResourcePool(final PoolKey key) {
		registryLock.lock();
		try {
			return pools.get(key);
		} finally {
			registryLock.unlock();
		}
	}

	ResourcePool<PoolKey, T> findResourcePool(final PoolKey key, final AllocationContext context) throws InterruptedException {
		if (!ClaimBudget.acquire(registryLock, context)) {
			return null;
		}
		try {
			return pools.get(key);
		} finally {
			registryLock.unlock();
		}
	}

	private List<ResourcePool<PoolKey, T>> snapshot(final AllocationContext context) throws InterruptedException {
		if (!ClaimBudget.acquire(registryLock, context)) {
			return null;
		}
		try {
			return new ArrayList<>(pools.values());
		} finally {
			registryLock.unlock();
		}
	}

	private List<ResourcePool<PoolKey, T>> snapshot() {
		registryLock.lock();
		try {
			return new ArrayList<>(pools.values());
		} finally {
			registryLock.unlock();
		}
	}

	int currentlyAllocated() {
		final List<ResourcePool<PoolKey, T>> all;
		registryLock.lock();
		try {
			all = new ArrayList<>(pools.values());
			all.addAll(poolsShuttingDown.keySet());
		} finally {
			registryLock.unlock();
		}
		int total = 0;
		for (final ResourcePool<PoolKey, T> pool : all) {
			total += pool.currentlyAllocated();
		}
		return total;
	}
}
