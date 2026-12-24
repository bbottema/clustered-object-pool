package org.bbottema.clusteredobjectpool.core;

import lombok.Getter;
import org.bbottema.clusteredobjectpool.core.api.LoadBalancingStrategy;
import org.bbottema.clusteredobjectpool.core.api.ResourceKey;
import org.bbottema.clusteredobjectpool.util.CompositeFuturesAsFutureTask;
import org.bbottema.genericobjectpool.AllocationContext;
import org.bbottema.genericobjectpool.CapacitySubscription;
import org.bbottema.genericobjectpool.ClaimOptions;
import org.bbottema.genericobjectpool.ExpirationPolicy;
import org.bbottema.genericobjectpool.GenericObjectPool;
import org.bbottema.genericobjectpool.PoolConfig;
import org.bbottema.genericobjectpool.PoolableObject;
import org.bbottema.genericobjectpool.util.Timeout;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Predicate;

import static java.util.Objects.requireNonNull;

/**
 * Collection of clusters, each containing a number of (generic-object-pool) resource pools. Relies on the native generic-object-pool behavior for
 * auto-replenishing and pre-allocating resources (prefilling the configured core size, growing on demand up to the maximum).
 * <p>
 * Can be used to configure high performance clusters of expensive resources that have a time-to-live.
 * <p>
 * <strong>Example use case:</strong><br>
 * Say you have two different mail clusters, each with several servers and each server able to handle multiple concurrent SMTP connections.<br>
 * The two cluster keys to the clusters, where each server is accessed round robin, and the objects in the respective cluster-pool are concurrent
 * open connections to the same mail server.
 * <ol>
 *    <li>Cluster 1, serverA, serverB, serverC</li>
 *    <li>Cluster 2, serverD, serverE</li>
 * </ol>
 *
 * Use stable keys. If a key's {@code hashCode()} or {@code equals()} tries to change this registry
 * during lookup, the nested operation throws {@link IllegalStateException}. Read-only queries and
 * operations on independent registries remain available.
 *
 * @param <ClusterKey> Anything, to identify a group of resources pools. For example {@code String} if your cluster
 *                      keys are names such as "cluster1" and "cluster2", or a {@link java.util.UUID}.
 * @param <PoolKey>    The resource for which multiple objects will be created in a generic-object-pool object pool.<br>
 *                     For example a javax.mail {@code Session} object for which multiple {@code Transport} connections can be created.
 * @param <T>          The resulting {@link PoolableObject} object that the allocators will create for the pool key.<br>
 *                     Continuing the example above, if the {@code PoolKey} is {@code Session}, then {@code T} could be {@code Transport}.
 */
@SuppressWarnings("unused")
public class ResourceClusters<ClusterKey, PoolKey, T> {

	private final RegistryLock registryLock = new RegistryLock();
	// Existing strategies remain serialized, but they never hold the registry's bookkeeping lock.
	private final Lock selectionLock = new ReentrantLock();
	private final Map<ClusterKey, RegisteredCluster> resourceClusters = new HashMap<>();
	@Getter @NotNull private final ClusterConfig<ClusterKey, PoolKey, T> clusterConfig;

	public ResourceClusters(final ClusterConfig<ClusterKey, PoolKey, T> clusterConfig) {
		this.clusterConfig = requireNonNull(clusterConfig, "clusterConfig");
	}

	/**
	 * Registers cluster-specific defaults for pools registered afterwards.
	 *
	 * @throws IllegalArgumentException if the cluster already exists
	 */
	public void registerResourceCluster(@NotNull final ClusterKey key,
			@NotNull final ClusterConfig<ClusterKey, PoolKey, T> config) {
		registryLock.requireIndependentChange();
		final RegisteredCluster cluster;
		registryLock.lock();
		try {
			if (resourceClusters.containsKey(key)) {
				throw new IllegalArgumentException("Cluster already exists for key " + key);
			}
			cluster = createCluster(key, config);
		} finally {
			registryLock.unlock();
		}
		prepareLegacySelection(cluster.pools);
	}

	/** Registers a pool using its cluster's default expiration policy and core/max sizing. */
	public void registerResourcePool(final ResourceKey<ClusterKey, PoolKey> key) {
		registerPool(key, cluster -> cluster.newDefaultPool(key));
	}

	/**
	 * Registers a new pool backed by Generic Object Pool; creates its cluster if necessary.
	 *
	 * @throws IllegalArgumentException if that pool is already registered
	 */
	public void registerResourcePool(@NotNull final ResourceKey<ClusterKey, PoolKey> key,
			@NotNull final ExpirationPolicy<T> expirationPolicy, final int corePoolSize, final int maxPoolSize) {
		registerPool(key, cluster -> newPool(key, expirationPolicy, corePoolSize, maxPoolSize, cluster.config.getThreadFactory()));
	}

	private void registerPool(final ResourceKey<ClusterKey, PoolKey> key, final Function<RegisteredCluster, GenericObjectPool<T>> create) {
		try {
			final RegisteredCluster cluster = findOrCreateCluster(key.getClusterKey());
			cluster.pools.register(key.getPoolKey(), () -> create.apply(cluster), true, null);
		} catch (InterruptedException interrupted) {
			// No interruptible wait is used by this legacy registration route.
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Pool registration interrupted", interrupted);
		}
	}

	/** Returns whether this cluster/pool identity has been registered. */
	public boolean isPoolRegistered(@NotNull final ResourceKey<ClusterKey, PoolKey> key) {
		final ResourcePools<PoolKey, T> cluster = findCluster(key.getClusterKey());
		return cluster != null && cluster.containsPool(key.getPoolKey());
	}

	/** Returns whether this cluster is registered. */
	public boolean isClusterRegistered(@NotNull final ClusterKey key) {
		return findCluster(key) != null;
	}

	/** Returns cluster-specific settings, or the global defaults. */
	@NotNull
	public ClusterConfig<ClusterKey, PoolKey, T> getClusterConfig(@NotNull final ClusterKey key) {
		final RegisteredCluster cluster = lookup(key);
		return cluster == null ? clusterConfig : cluster.config;
	}

	/** Can any member reuse or allocate an object? This neither claims an object nor advances load balancing. */
	public boolean hasCapacity(final ClusterKey key) {
		return hasCapacity(key, pool -> true);
	}

	/** Checks only eligible members, for example those serving the caller's region. */
	public boolean hasCapacity(final ClusterKey key, @NotNull final Predicate<PoolKey> eligible) {
		final ResourcePools<PoolKey, T> cluster = findCluster(key);
		return cluster != null && cluster.hasCapacity(eligible);
	}

	/**
	 * Wake a producer when a member gains capacity or the cluster membership changes. Recheck capacity after
	 * subscribing and whenever signalled. Keep the listener brief and close the subscription before removing
	 * the cluster. An invocation already in progress may finish after close.
	 */
	@NotNull
	public CapacitySubscription onCapacityChange(final ClusterKey key, @NotNull final Runnable listener) {
		final ResourcePools<PoolKey, T> cluster = findCluster(key);
		if (cluster == null) {
			throw new IllegalStateException("Register the cluster before observing its capacity");
		}
		return cluster.subscribe(requireNonNull(listener, "listener"));
	}

	/**
	 * Wake selectors when your application allows a pool to serve requests again. For example, an
	 * application might temporarily exclude one destination during maintenance. Capture this signal
	 * before starting selection and run it after updating the state read by your eligibility predicate.
	 * <p>
	 * The signal wakes callers waiting to select a pool in this cluster. They check their own predicates
	 * again within the original timeout. Running the signal takes no pool lock, invokes no application
	 * callbacks and leaves the load balancer alone. A replacement cluster needs its own signal.
	 *
	 * @return a signal for the currently registered cluster
	 * @throws IllegalStateException if the cluster is unknown
	 * @see #selectPoolFromCluster(Object, ClaimOptions, Predicate)
	 * @see #selectPoolCandidates(Object, ClaimOptions, Predicate)
	 * @since 5.1.0
	 */
	@NotNull
	public Runnable eligibilitySignal(final ClusterKey key) {
		final ResourcePools<PoolKey, T> cluster = findCluster(key);
		if (cluster == null) {
			throw new IllegalStateException("Register the cluster before requesting its eligibility signal");
		}
		return cluster.eligibilitySignal();
	}

	/** Waits for any member with room, keeping the legacy allocator's untimed preparation contract. */
	@Nullable
	public PoolableObject<T> claimResourceFromCluster(final ClusterKey key) throws InterruptedException {
		final RegisteredCluster cluster = findOrCreateCluster(key);
		final Timeout timeout = cluster.config.getClaimTimeout();
		if (timeout.getDuration() <= 0) {
			return cluster.pools.claimImmediately(cluster.strategy());
		}
		final AllocationContext wait = ClaimOptions.withoutTimeout().start().limitedTo(timeout);
		return claimAvailable(cluster, wait, true);
	}

	private PoolableObject<T> claimAvailable(final RegisteredCluster cluster,
			final AllocationContext budget, final boolean legacy) throws InterruptedException {
		while (ClaimBudget.active(budget)) {
			final ResourcePool<PoolKey, T> selected = cluster.pools.cycle(cluster.strategy(), budget);
			if (selected == null || !ClaimBudget.active(budget)) {
				return null;
			}
			// A competing borrower may have won since selection. Only a combined claim may reconsider.
			// A lost place retires that candidate's cancellation handlers. Each visit needs its own
			// registration scope, with the original start time and claim identity.
			final PoolableObject<T> object = selected.claimIfAvailable(legacy ? null
					: ClaimBudget.applyClusterTimeout(budget, cluster.config.getClaimTimeout()));
			if (object != null || !budget.isCapacityWaitAllowed()) {
				return object;
			}
		}
		return null;
	}

	/**
	 * Selects which registered pool will supply a resource, using the cluster's load balancer without borrowing a resource yet.
	 *
	 * <p>Use this when your application needs to know the selected pool before doing other work, such as loading
	 * destination-specific configuration. Inspect {@link ResourcePoolSelection#getPoolKey() the selected pool's key},
	 * perform that work, then call {@link ResourcePoolSelection#claim()} when ready. No resource is held on your behalf
	 * during the intervening work; the pool does not perform or manage that work.</p>
	 *
	 * <p>Selection does not reserve capacity. If you are ready to borrow immediately, use
	 * {@link #claimResourceFromCluster(Object)} to select and acquire in one call.</p>
	 *
	 * <p>This method does not register or initialize a pool. Selection uses the configured cluster timeout; the returned
	 * selection can later claim from that same registration. An unknown or empty cluster throws {@link IllegalStateException};
	 * a timeout returns null.</p>
	 */
	@Nullable
	public ResourcePoolSelection<PoolKey, T> selectPoolFromCluster(final ClusterKey key) throws InterruptedException {
		return selectPoolFromCluster(key, ClaimOptions.withoutTimeout());
	}

	/**
	 * Gives your application an ordered list of pools it can consider, without borrowing an object yet.
	 * For example, a client can consider another service destination if opening a connection to the first one fails.
	 * Your application decides which failures justify moving on; this library does not retry application work.
	 * <p>
	 * The list is immutable and contains each current pool registration once.
	 * The first candidate uses the normal shared load-balancing position. Remaining candidates use the same strategy
	 * on a private collection, excluding those already visited, so another operation's ordinary selection is not
	 * advanced for each potential alternative. Later registration or replacement does not change this list.
	 * A retired selection fails when claimed, rather than switching to its replacement.
	 * <p>
	 * No capacity is reserved, and a selection needs no cleanup. When ready, call
	 * {@link ResourcePoolSelection#claim(ClaimOptions)} on the chosen candidate. Selection and claiming have separate
	 * timeout budgets, capped by a positive cluster timeout. Pass your remaining application budget when claiming
	 * if both must fit one deadline. A busy pool is not necessarily a failed destination.
	 *
	 * @param key the cluster whose registered pools should be considered
	 * @param options cancellation and timeout controls for selecting the list, not for subsequent claims
	 * @return candidates in selection order, or null if the selection budget expires
	 * @throws InterruptedException if the selection is interrupted
	 * @since 4.3.0
	 */
	@Nullable
	public List<ResourcePoolSelection<PoolKey, T>> selectPoolCandidates(final ClusterKey key, @NotNull final ClaimOptions options)
			throws InterruptedException {
		return selectPoolCandidates(key, options, pool -> true);
	}

	/**
	 * Choose the first candidate from eligible members with room. If no member qualifies, return the captured
	 * registrations without advancing the strategy so the caller can account for the skipped members.
	 * The eligibility test runs during selection and must be fast and side-effect free. When the set of permitted
	 * destinations changes, run the signal from {@link #eligibilitySignal(Object)} to wake waiting selectors.
	 */
	@Nullable
	public List<ResourcePoolSelection<PoolKey, T>> selectPoolCandidates(final ClusterKey key, @NotNull final ClaimOptions options,
			@NotNull final Predicate<PoolKey> eligible) throws InterruptedException {
		registryLock.requireIndependentChange();
		requireNonNull(eligible, "eligible");
		final Claim claim = startClaim(key, options, false);
		if (claim == null) {
			return null;
		}
		final RegisteredCluster cluster = claim.requireCluster();
		final AllocationContext context = claim.context;
		final List<ResourcePool<PoolKey, T>> candidates = cluster.pools.candidates(cluster.strategy(), context, eligible);
		if (candidates == null || !ClaimBudget.active(context)) {
			return null;
		}
		final List<ResourcePoolSelection<PoolKey, T>> selections = new ArrayList<>();
		for (final ResourcePool<PoolKey, T> candidate : candidates) {
			selections.add(new ResourcePoolSelection<>(candidate, cluster.config.getClaimTimeout()));
		}
		return Collections.unmodifiableList(selections);
	}

	/** Lists the pools your application can consider, using the cluster's normal timeout; see {@link #selectPoolCandidates(Object, ClaimOptions)}. */
	@Nullable
	public List<ResourcePoolSelection<PoolKey, T>> selectPoolCandidates(final ClusterKey key) throws InterruptedException {
		return selectPoolCandidates(key, ClaimOptions.withoutTimeout());
	}

	/**
	 * Cancellable, time-bounded counterpart of {@link #selectPoolFromCluster(Object)}. The cluster timeout can shorten
	 * the supplied budget. A running application load-balancing callback must return cooperatively before cancellation
	 * or timeout can be reported. Subsequent acquisition has its own budget; see {@link ResourcePoolSelection#claim(ClaimOptions)}.
	 */
	@Nullable
	public ResourcePoolSelection<PoolKey, T> selectPoolFromCluster(final ClusterKey key, @NotNull final ClaimOptions options)
			throws InterruptedException {
		return selectPoolFromCluster(key, options, pool -> true);
	}

	/**
	 * Choose a pool with room among the destinations your application permits. For example, you can
	 * skip pools undergoing maintenance. If the permitted pools are full, selection waits for room
	 * within the supplied budget. A cluster configured with a zero wait tries once.
	 *
	 * @param key the cluster to search
	 * @param options the caller's timeout and cancellation controls
	 * @param eligible which pools may serve this request. Keep the predicate quick and side-effect free.
	 * @return the selected registration or null if time ran out or no place was available within the wait limit
	 * @throws IllegalStateException if the cluster is unknown, empty or has no eligible member
	 * @throws InterruptedException if selection is interrupted
	 * @see #eligibilitySignal(Object)
	 * @since 5.1.0
	 */
	@Nullable
	public ResourcePoolSelection<PoolKey, T> selectPoolFromCluster(final ClusterKey key, @NotNull final ClaimOptions options,
			@NotNull final Predicate<PoolKey> eligible) throws InterruptedException {
		registryLock.requireIndependentChange();
		requireNonNull(eligible, "eligible");
		final Claim claim = startClaim(key, options, false);
		if (claim == null) {
			return null;
		}
		final RegisteredCluster cluster = claim.requireCluster();
		final AllocationContext context = claim.context;
		final ResourcePool<PoolKey, T> selected = cluster.pools.cycle(cluster.strategy(), context, eligible);
		return selected == null || !ClaimBudget.active(context) ? null
				: new ResourcePoolSelection<>(selected, cluster.config.getClaimTimeout());
	}

	/**
	 * Selects one pool and acquires a resource with optional cancellation and one total budget. The configured cluster
	 * timeout can shorten, but never extend, the caller's budget. Returns null on timeout; cancellation throws
	 * {@link java.util.concurrent.CancellationException}. A running application callback must return cooperatively.
	 *
	 * @since 4.1.0
	 */
	@Nullable
	public PoolableObject<T> claimResourceFromCluster(final ClusterKey key, final ClaimOptions options) throws InterruptedException {
		final Claim claim = startClaim(key, options, true);
		return claim == null ? null : claimAvailable(claim.cluster, claim.context, false);
	}

	/**
	 * Addressed counterpart of {@link #selectPoolFromCluster(Object)}: selects an already registered pool without
	 * running the load balancer, initializing the pool or allocating a resource. Unlike an addressed claim, this method
	 * never registers a missing pool. Missing registrations throw {@link IllegalStateException}.
	 * If you are ready to borrow immediately, use {@link #claimResourceFromPool(ResourceKey)} instead.
	 */
	@Nullable
	public ResourcePoolSelection<PoolKey, T> selectPool(final ResourceKey<ClusterKey, PoolKey> key) throws InterruptedException {
		return selectPool(key, ClaimOptions.withoutTimeout());
	}

	/**
	 * Cancellable, time-bounded counterpart of {@link #selectPool(ResourceKey)}. Returns null on timeout;
	 * cancellation throws {@link java.util.concurrent.CancellationException}. Subsequent acquisition starts a new budget.
	 */
	@Nullable
	public ResourcePoolSelection<PoolKey, T> selectPool(final ResourceKey<ClusterKey, PoolKey> key, @NotNull final ClaimOptions options)
			throws InterruptedException {
		final Claim claim = startClaim(key.getClusterKey(), options, false);
		if (claim == null) {
			return null;
		}
		final ResourcePool<PoolKey, T> selected = claim.cluster == null ? null
				: claim.cluster.pools.findResourcePool(key.getPoolKey(), claim.context);
		if (!ClaimBudget.active(claim.context)) {
			return null;
		}
		if (selected == null) {
			throw new IllegalStateException("Register this pool before selecting it");
		}
		return new ResourcePoolSelection<>(selected, claim.cluster.config.getClaimTimeout());
	}

	/**
	 * Choose a pool for work you can defer if every destination is busy. For example, a renderer can keep using
	 * its current worker while the faster cluster is full. Selection leaves every place available to other callers.
	 * Use {@link ResourcePoolSelection#tryClaim(ClaimOptions)} to handle a competing borrower after selection.
	 *
	 * @return the strategy's choice, or empty when no member has room
	 * @throws TimeoutException if the time for inspecting the cluster runs out
	 * @throws InterruptedException if interrupted
	 */
	@NotNull
	public Optional<ResourcePoolSelection<PoolKey, T>> trySelectPoolFromCluster(final ClusterKey key,
			@NotNull final ClaimOptions options) throws InterruptedException, TimeoutException {
		return trySelectPoolFromCluster(key, options, pool -> true);
	}

	/**
	 * Choose among permitted pools with room. The predicate runs under the same lock as
	 * {@link #selectPoolFromCluster(Object, ClaimOptions, Predicate)}. Keep it quick and side-effect free.
	 * If nothing qualifies the strategy keeps its turn. Unknown or empty clusters still fail.
	 *
	 * @return the chosen registration, or empty when every member is busy or excluded
	 * @throws TimeoutException if the selection budget expires
	 * @throws InterruptedException if interrupted
	 */
	@NotNull
	public Optional<ResourcePoolSelection<PoolKey, T>> trySelectPoolFromCluster(final ClusterKey key,
			@NotNull final ClaimOptions options, @NotNull final Predicate<PoolKey> eligible)
			throws InterruptedException, TimeoutException {
		registryLock.requireIndependentChange();
		requireNonNull(eligible, "eligible");
		final Claim claim = startClaim(key, options, false);
		if (claim == null) {
			throw new TimeoutException("The budget expired before a cluster could be selected.");
		}
		final RegisteredCluster cluster = claim.requireCluster();
		final List<ResourcePool<PoolKey, T>> ready = cluster.pools.selectReady(cluster.strategy(), claim.context, false, eligible);
		if (!ClaimBudget.active(claim.context)) {
			throw new TimeoutException("The budget expired while choosing a pool in the cluster.");
		}
		if (ready == null || ready.isEmpty()) {
			return Optional.empty();
		}
		return Optional.of(new ResourcePoolSelection<>(ready.get(0), cluster.config.getClaimTimeout()));
	}

	/** Claims from the specified pool, registering it once if needed, using the legacy configured wait timeout. */
	@Nullable
	public PoolableObject<T> claimResourceFromPool(final ResourceKey<ClusterKey, PoolKey> key) throws InterruptedException {
		final RegisteredCluster cluster = findOrCreateCluster(key.getClusterKey());
		return cluster.registeredPool(key, null).claim(cluster.config.getClaimTimeout());
	}

	/**
	 * Claims from the specified pool using the same cancellation and budget contract as
	 * {@link #claimResourceFromCluster(Object, ClaimOptions)}. Concurrent first callers share one registration.
	 * Once initialization starts it is pool-owned: cancelling its first caller does not delete a neighbour's pool.
	 * Acquisition cancellation ends at handoff and does not revoke a borrowed object.
	 *
	 * @since 4.1.0
	 */
	@Nullable
	public PoolableObject<T> claimResourceFromPool(final ResourceKey<ClusterKey, PoolKey> key, final ClaimOptions options)
			throws InterruptedException {
		final Claim claim = startClaim(key.getClusterKey(), options, true);
		if (claim == null) {
			return null;
		}
		final ResourcePool<PoolKey, T> pool = claim.cluster.registeredPool(key, claim.context);
		return pool == null || !ClaimBudget.active(claim.context) ? null : pool.claim(claim.context);
	}

	/** Delegates to the matching-only route with the applicable cluster's configured timeout. */
	@Nullable
	public PoolableObject<T> claimMatchingResourceFromPool(@NotNull final ResourceKey<ClusterKey, PoolKey> key,
			@NotNull final Predicate<PoolableObject<T>> predicate) throws InterruptedException {
		return claimMatchingResourceFromPool(key, predicate, getClusterConfig(key.getClusterKey()).getClaimTimeout());
	}

	/** Claims an already available matching resource. Never registers a pool or allocates a resource. */
	@Nullable
	public PoolableObject<T> claimMatchingResourceFromPool(@NotNull final ResourceKey<ClusterKey, PoolKey> key,
			@NotNull final Predicate<PoolableObject<T>> predicate, @NotNull final Timeout timeout) throws InterruptedException {
		registryLock.requireIndependentChange();
		final ResourcePools<PoolKey, T> cluster = findCluster(key.getClusterKey());
		return cluster == null ? null : cluster.claimMatchingResource(key.getPoolKey(), predicate, timeout);
	}

	/**
	 * Matching-only counterpart of {@link #claimResourceFromPool(ResourceKey, ClaimOptions)}. An absent or not-yet-
	 * initialized pool stays uninitialized. Keep the predicate fast and side-effect free; it runs under pool bookkeeping.
	 *
	 * @since 4.1.0
	 */
	@Nullable
	public PoolableObject<T> claimMatchingResourceFromPool(@NotNull final ResourceKey<ClusterKey, PoolKey> key,
			@NotNull final Predicate<PoolableObject<T>> predicate, final ClaimOptions options) throws InterruptedException {
		registryLock.requireIndependentChange();
		final Claim claim = startClaim(key.getClusterKey(), options, false);
		return claim == null || claim.cluster == null ? null
				: claim.cluster.pools.claimMatchingResource(key.getPoolKey(), predicate, claim.context);
	}

	/** Counts live resources, including pools whose retirement is still in progress. */
	public int countLiveResources() {
		int total = 0;
		for (final ResourcePools<PoolKey, T> cluster : clustersSnapshot()) {
			total += cluster.currentlyAllocated();
		}
		return total;
	}

	/** Delegates to {@link #shutdownPool(Object)} for all pool keys. */
	public Future<?> shutDown() {
		return shutdownPool(null);
	}

	/**
	 * Retires currently registered pools for this key (all keys when null). The future includes in-progress
	 * initialization and disposal. Later registrations are new work; the clusters remain reusable after shutdown.
	 */
	public Future<Void> shutdownPool(@Nullable final PoolKey key) {
		registryLock.requireIndependentChange();
		final List<Future<Void>> completions = new ArrayList<>();
		for (final ResourcePools<PoolKey, T> cluster : clustersSnapshot()) {
			completions.add(cluster.shutdownPool(key));
		}
		return CompositeFuturesAsFutureTask.ofFutures(completions);
	}

	/**
	 * Forgets an unused cluster and its settings, so a long-lived registry need not keep every cluster it has ever hosted.
	 * First shut down its pools and await their shutdown futures; this method does not close resources or wait for disposal.
	 * It returns false while a pool is still registered or shutting down, and true once the cluster has been removed
	 * (including when it was already absent).
	 * <p>
	 * Ordinary shutdown still retains the cluster's configuration for reuse. Calling this method opts out of that retention:
	 * a later registration with the same key starts a new cluster, using newly supplied settings or the registry defaults.
	 * Earlier selections remain retired; a registration already targeting the removed cluster fails instead of silently
	 * adding a pool to an unreachable registry. No allocator or load-balancing callbacks run during removal.
	 *
	 * @param key the cluster whose configuration is no longer needed
	 * @return whether the cluster is now absent
	 */
	public boolean removeEmptyCluster(@NotNull final ClusterKey key) {
		registryLock.requireIndependentChange();
		registryLock.lock();
		try {
			final RegisteredCluster cluster = resourceClusters.get(key);
			if (cluster != null && !cluster.pools.retireIfEmpty()) {
				return false;
			}
			resourceClusters.values().remove(cluster);
			return true;
		} finally {
			registryLock.unlock();
		}
	}

	/** Pin membership and settings together. A replacement must never change a selection's strategy or timeout. */
	private final class RegisteredCluster {
		private final ClusterConfig<ClusterKey, PoolKey, T> config;
		private final ResourcePools<PoolKey, T> pools;

		private RegisteredCluster(final ClusterConfig<ClusterKey, PoolKey, T> config) {
			this.config = config;
			pools = new ResourcePools<>(() -> strategy().createCollectionForCycling(), selectionLock, registryLock);
		}

		@SuppressWarnings("unchecked")
		private LoadBalancingStrategy<ResourcePool<PoolKey, T>, Collection<ResourcePool<PoolKey, T>>> strategy() {
			return config.getLoadBalancingStrategy();
		}

		private ResourcePool<PoolKey, T> registeredPool(final ResourceKey<ClusterKey, PoolKey> key, final AllocationContext context)
				throws InterruptedException {
			return pools.register(key.getPoolKey(), () -> newDefaultPool(key), false, context);
		}

		private GenericObjectPool<T> newDefaultPool(final ResourceKey<ClusterKey, PoolKey> key) {
			return newPool(key, config.getDefaultExpirationPolicy(), config.getDefaultCorePoolSize(),
					config.getDefaultMaxPoolSize(), config.getThreadFactory());
		}
	}

	private final class Claim {
		private final RegisteredCluster cluster;
		private final AllocationContext context;

		private Claim(final RegisteredCluster cluster, final AllocationContext context) {
			this.cluster = cluster;
			this.context = context;
		}

		private RegisteredCluster requireCluster() {
			if (cluster == null) {
				throw new IllegalStateException("Register a pool before selecting from this cluster");
			}
			return cluster;
		}
	}

	private Claim startClaim(final ClusterKey key, final ClaimOptions options, final boolean create) throws InterruptedException {
		if (create) {
			registryLock.requireIndependentChange();
		}
		final AllocationContext context = requireNonNull(options, "options").start();
		if (!ClaimBudget.acquire(registryLock, context)) {
			return null;
		}
		final Claim claim;
		try {
			final RegisteredCluster registered = resourceClusters.get(key);
			final ClusterConfig<ClusterKey, PoolKey, T> config = registered == null ? clusterConfig : registered.config;
			final AllocationContext limited = ClaimBudget.applyClusterTimeout(context, config.getClaimTimeout());
			if (!ClaimBudget.active(limited)) {
				return null;
			}
			claim = new Claim(registered == null && create ? createCluster(key, config) : registered, limited);
		} finally {
			registryLock.unlock();
		}
		if (create && !claim.cluster.pools.prepareSelection(claim.context)) {
			return null;
		}
		return claim;
	}

	private GenericObjectPool<T> newPool(final ResourceKey<ClusterKey, PoolKey> key, final ExpirationPolicy<T> expiration,
			final int coreSize, final int maxSize, @Nullable final ThreadFactory selected) {
		final ThreadFactory workers = selected != null ? selected : clusterConfig.getThreadFactory();
		final PoolConfig.PoolConfigBuilder<T> settings = PoolConfig.<T>builder()
				.corePoolsize(coreSize).maxPoolsize(maxSize).expirationPolicy(expiration);
		if (workers != null) {
			settings.threadFactory(workers);
		}
		return new GenericObjectPool<>(settings.build(), clusterConfig.getAllocatorFactory().create(key));
	}

	private RegisteredCluster findOrCreateCluster(final ClusterKey key) throws InterruptedException {
		registryLock.requireIndependentChange();
		final RegisteredCluster cluster;
		registryLock.lock();
		try {
			final RegisteredCluster present = resourceClusters.get(key);
			cluster = present != null ? present : createCluster(key, clusterConfig);
		} finally {
			registryLock.unlock();
		}
		cluster.pools.prepareSelection(null);
		return cluster;
	}

	/** Caller holds registryLock. The strategy factory itself runs later under its separate serialization gate. */
	private RegisteredCluster createCluster(final ClusterKey key, final ClusterConfig<ClusterKey, PoolKey, T> config) {
		final RegisteredCluster cluster = new RegisteredCluster(config);
		resourceClusters.put(key, cluster);
		return cluster;
	}

	private RegisteredCluster lookup(final ClusterKey key) {
		registryLock.lock();
		try {
			return resourceClusters.get(key);
		} finally {
			registryLock.unlock();
		}
	}

	private ResourcePools<PoolKey, T> findCluster(final ClusterKey key) {
		final RegisteredCluster registered = lookup(key);
		return registered == null ? null : registered.pools;
	}

	private List<ResourcePools<PoolKey, T>> clustersSnapshot() {
		final List<ResourcePools<PoolKey, T>> clusters = new ArrayList<>();
		registryLock.lock();
		try {
			for (final RegisteredCluster cluster : resourceClusters.values()) {
				clusters.add(cluster.pools);
			}
			return clusters;
		} finally {
			registryLock.unlock();
		}
	}

	private void prepareLegacySelection(final ResourcePools<PoolKey, T> cluster) {
		try {
			cluster.prepareSelection(null);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Cluster registration interrupted", interrupted);
		}
	}
}
