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
import java.util.concurrent.Future;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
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
 * @param <ClusterKey> Anything, to identify a group of resources pools. For example {@code String} if your cluster
 *  *                  keys are going to be "cluster1", "cluster2" etc. Or {@code UUID} for uuid's (or again String for {@code UUID.toString()}).
 * @param <PoolKey>    The resource for which multiple objects will be created in a generic-object-pool object pool.<br>
 *                     For example a javax.mail {@code Session} object for which multiple {@code Transport} connections can be created.
 * @param <T>          The resulting {@link PoolableObject} object that the allocators will create for the pool key.<br>
 *                     Continuing the example above, if the {@code PoolKey} is {@code Session}, then {@code T} could be {@code Transport}.
 */
@SuppressWarnings("unused")
public class ResourceClusters<ClusterKey, PoolKey, T> {

	private final Lock registryLock = new ReentrantLock();
	// Existing strategies remain serialized, but they never hold the registry's bookkeeping lock.
	private final Lock selectionLock = new ReentrantLock();
	private final Map<ClusterKey, ResourcePools<PoolKey, T>> resourceClusters = new HashMap<>();
	private final Map<ClusterKey, ClusterConfig<ClusterKey, PoolKey, T>> resourceClusterConfigs = new HashMap<>();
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
		final ResourcePools<PoolKey, T> cluster;
		registryLock.lock();
		try {
			if (resourceClusters.containsKey(key)) {
				throw new IllegalArgumentException("Cluster already exists for key " + key);
			}
			resourceClusterConfigs.put(key, config);
			cluster = createCluster(key);
		} finally {
			registryLock.unlock();
		}
		prepareLegacySelection(cluster);
	}

	/** Registers a pool using its cluster's default expiration policy and core/max sizing. */
	public void registerResourcePool(final ResourceKey<ClusterKey, PoolKey> key) {
		final ClusterConfig<ClusterKey, PoolKey, T> config = getClusterConfig(key.getClusterKey());
		registerResourcePool(key, config.getDefaultExpirationPolicy(), config.getDefaultCorePoolSize(), config.getDefaultMaxPoolSize());
	}

	/**
	 * Registers a new pool backed by Generic Object Pool; creates its cluster if necessary.
	 *
	 * @throws IllegalArgumentException if that pool is already registered
	 */
	public void registerResourcePool(@NotNull final ResourceKey<ClusterKey, PoolKey> key,
			@NotNull final ExpirationPolicy<T> expirationPolicy, final int corePoolSize, final int maxPoolSize) {
		try {
			final ResourcePools<PoolKey, T> cluster = findOrCreateCluster(key.getClusterKey(), null);
			cluster.register(key.getPoolKey(), () -> newPool(key, expirationPolicy, corePoolSize, maxPoolSize), true, null);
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
		registryLock.lock();
		try {
			return resourceClusterConfigs.getOrDefault(key, clusterConfig);
		} finally {
			registryLock.unlock();
		}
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
		final ResourcePools<PoolKey, T> cluster = findOrCreateCluster(key, null);
		final Timeout timeout = getClusterConfig(key).getClaimTimeout();
		if (timeout.getDuration() <= 0) {
			return cluster.claimImmediately(getLoadBalancingStrategy(key));
		}
		final AllocationContext wait = ClaimOptions.withoutTimeout().start().limitedTo(timeout);
		return claimAvailable(key, cluster, wait, true);
	}

	private PoolableObject<T> claimAvailable(final ClusterKey key, final ResourcePools<PoolKey, T> cluster,
			final AllocationContext budget, final boolean legacy) throws InterruptedException {
		while (ClaimBudget.active(budget)) {
			final ResourcePool<PoolKey, T> selected = cluster.cycle(getLoadBalancingStrategy(key), budget);
			if (selected == null || !ClaimBudget.active(budget)) {
				return null;
			}
			// A competing borrower may have won since selection. Only a combined claim may reconsider.
			final PoolableObject<T> object = selected.claimIfAvailable(legacy ? null
					: ClaimBudget.applyClusterTimeout(budget, getClusterConfig(key).getClaimTimeout()));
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
		requireNonNull(eligible, "eligible");
		final AllocationContext context = startClaim(key, options);
		if (context == null) {
			return null;
		}
		final ResourcePools<PoolKey, T> cluster = findCluster(key, context);
		if (!ClaimBudget.active(context)) {
			return null;
		}
		if (cluster == null) {
			throw new IllegalStateException("Register a pool before selecting from this cluster");
		}
		final List<ResourcePool<PoolKey, T>> candidates = cluster.candidates(getLoadBalancingStrategy(key), context, eligible);
		if (candidates == null || !ClaimBudget.active(context)) {
			return null;
		}
		final List<ResourcePoolSelection<PoolKey, T>> selections = new ArrayList<>();
		for (final ResourcePool<PoolKey, T> candidate : candidates) {
			selections.add(new ResourcePoolSelection<>(candidate, getClusterConfig(key).getClaimTimeout()));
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
		requireNonNull(eligible, "eligible");
		final AllocationContext context = startClaim(key, options);
		if (context == null) {
			return null;
		}
		final ResourcePools<PoolKey, T> cluster = findCluster(key, context);
		if (!ClaimBudget.active(context)) {
			return null;
		}
		if (cluster == null) {
			throw new IllegalStateException("Register a pool before selecting from this cluster");
		}
		final ResourcePool<PoolKey, T> selected = cluster.cycle(getLoadBalancingStrategy(key), context, eligible);
		return selected == null || !ClaimBudget.active(context) ? null
				: new ResourcePoolSelection<>(selected, getClusterConfig(key).getClaimTimeout());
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
		final AllocationContext context = startClaim(key, options);
		if (context == null) {
			return null;
		}
		final ResourcePools<PoolKey, T> cluster = findOrCreateCluster(key, context);
		if (cluster == null) {
			return null;
		}
		return claimAvailable(key, cluster, context, false);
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
		final AllocationContext context = startClaim(key.getClusterKey(), options);
		if (context == null) {
			return null;
		}
		final ResourcePools<PoolKey, T> cluster = findCluster(key.getClusterKey(), context);
		final ResourcePool<PoolKey, T> selected = cluster == null ? null : cluster.findResourcePool(key.getPoolKey(), context);
		if (!ClaimBudget.active(context)) {
			return null;
		}
		if (selected == null) {
			throw new IllegalStateException("Register this pool before selecting it");
		}
		return new ResourcePoolSelection<>(selected, getClusterConfig(key.getClusterKey()).getClaimTimeout());
	}

	/** Claims from the specified pool, registering it once if needed, using the legacy configured wait timeout. */
	@Nullable
	public PoolableObject<T> claimResourceFromPool(final ResourceKey<ClusterKey, PoolKey> key) throws InterruptedException {
		final ResourcePool<PoolKey, T> pool = registeredPool(key, null);
		return pool.claim(getClusterConfig(key.getClusterKey()).getClaimTimeout());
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
		final AllocationContext context = startClaim(key.getClusterKey(), options);
		if (context == null) {
			return null;
		}
		final ResourcePool<PoolKey, T> pool = registeredPool(key, context);
		return pool == null || !ClaimBudget.active(context) ? null : pool.claim(context);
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
		final AllocationContext context = startClaim(key.getClusterKey(), options);
		if (context == null || !ClaimBudget.acquire(registryLock, context)) {
			return null;
		}
		final ResourcePools<PoolKey, T> cluster;
		try {
			cluster = resourceClusters.get(key.getClusterKey());
		} finally {
			registryLock.unlock();
		}
		return cluster == null || !ClaimBudget.active(context) ? null : cluster.claimMatchingResource(key.getPoolKey(), predicate, context);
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
		registryLock.lock();
		try {
			final ResourcePools<PoolKey, T> cluster = resourceClusters.get(key);
			if (cluster != null && !cluster.retireIfEmpty()) {
				return false;
			}
			resourceClusters.remove(key);
			resourceClusterConfigs.remove(key);
			return true;
		} finally {
			registryLock.unlock();
		}
	}

	private AllocationContext startClaim(final ClusterKey key, final ClaimOptions options) throws InterruptedException {
		final AllocationContext context = requireNonNull(options, "options").start();
		if (!ClaimBudget.acquire(registryLock, context)) {
			return null;
		}
		try {
			final AllocationContext limited = ClaimBudget.applyClusterTimeout(context,
					resourceClusterConfigs.getOrDefault(key, clusterConfig).getClaimTimeout());
			return ClaimBudget.active(limited) ? limited : null;
		} finally {
			registryLock.unlock();
		}
	}

	private ResourcePool<PoolKey, T> registeredPool(final ResourceKey<ClusterKey, PoolKey> key, final AllocationContext context)
			throws InterruptedException {
		final ResourcePools<PoolKey, T> cluster = findOrCreateCluster(key.getClusterKey(), context);
		if (cluster == null) {
			return null;
		}
		final ClusterConfig<ClusterKey, PoolKey, T> config = getClusterConfig(key.getClusterKey());
		return cluster.register(key.getPoolKey(), () -> newPool(key, config.getDefaultExpirationPolicy(),
				config.getDefaultCorePoolSize(), config.getDefaultMaxPoolSize()), false, context);
	}

	private GenericObjectPool<T> newPool(final ResourceKey<ClusterKey, PoolKey> key, final ExpirationPolicy<T> expiration,
			final int coreSize, final int maxSize) {
		return new GenericObjectPool<>(PoolConfig.<T>builder().corePoolsize(coreSize).maxPoolsize(maxSize)
				.expirationPolicy(expiration).build(), clusterConfig.getAllocatorFactory().create(key));
	}

	private ResourcePools<PoolKey, T> findOrCreateCluster(final ClusterKey key, final AllocationContext context)
			throws InterruptedException {
		if (!ClaimBudget.acquire(registryLock, context)) {
			return null;
		}
		final ResourcePools<PoolKey, T> cluster;
		try {
			if (!ClaimBudget.active(context)) {
				return null;
			}
			cluster = resourceClusters.containsKey(key) ? resourceClusters.get(key) : createCluster(key);
		} finally {
			registryLock.unlock();
		}
		return cluster.prepareSelection(context) ? cluster : null;
	}

	/** Caller holds registryLock. The strategy factory itself runs later under its separate serialization gate. */
	private ResourcePools<PoolKey, T> createCluster(final ClusterKey key) {
		final ResourcePools<PoolKey, T> cluster = new ResourcePools<>(
				() -> getLoadBalancingStrategy(key).createCollectionForCycling(), selectionLock);
		resourceClusters.put(key, cluster);
		return cluster;
	}

	private ResourcePools<PoolKey, T> findCluster(final ClusterKey key) {
		registryLock.lock();
		try {
			return resourceClusters.get(key);
		} finally {
			registryLock.unlock();
		}
	}

	private ResourcePools<PoolKey, T> findCluster(final ClusterKey key, final AllocationContext context) throws InterruptedException {
		if (!ClaimBudget.acquire(registryLock, context)) {
			return null;
		}
		try {
			return resourceClusters.get(key);
		} finally {
			registryLock.unlock();
		}
	}

	private List<ResourcePools<PoolKey, T>> clustersSnapshot() {
		registryLock.lock();
		try {
			return new ArrayList<>(resourceClusters.values());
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

	@SuppressWarnings("unchecked")
	private LoadBalancingStrategy<ResourcePool<PoolKey, T>, Collection<ResourcePool<PoolKey, T>>> getLoadBalancingStrategy(final ClusterKey key) {
		return getClusterConfig(key).getLoadBalancingStrategy();
	}
}
