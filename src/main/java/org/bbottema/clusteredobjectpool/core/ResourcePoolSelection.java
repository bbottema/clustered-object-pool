package org.bbottema.clusteredobjectpool.core;

import org.bbottema.genericobjectpool.AllocationContext;
import org.bbottema.genericobjectpool.ClaimOptions;
import org.bbottema.genericobjectpool.PoolableObject;
import org.bbottema.genericobjectpool.util.Timeout;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Optional;
import java.util.concurrent.TimeoutException;

import static java.util.Objects.requireNonNull;

/**
 * A selected pool registration, not a borrowed resource. See {@link ResourceClusters#selectPoolFromCluster(Object)}
 * for when to select a destination before borrowing from it.
 * Holding this object does not reserve capacity or keep the pool alive; there is nothing to close or release.
 * Retirement makes later claims fail rather than silently using a replacement registered with the same key.
 *
 * @param <PoolKey> identity of the selected pool
 * @param <T> resource produced by that pool
 */
public final class ResourcePoolSelection<PoolKey, T> {

	private final ResourcePool<PoolKey, T> pool;
	private final Timeout claimTimeout;

	ResourcePoolSelection(final ResourcePool<PoolKey, T> pool, final Timeout claimTimeout) {
		this.pool = pool;
		this.claimTimeout = claimTimeout;
	}

	/** Can this original registration take a claim now? Another caller can take the place before you claim it. */
	public boolean hasCapacity() {
		return pool.hasCapacity();
	}

	/**
	 * Is this the original, still registered pool? Use this when looking up settings by key after selection.
	 * Reusing the key for a new pool leaves this selection retired. A concurrent shutdown can still win
	 * between this check and a claim.
	 *
	 * @since 5.1.0
	 */
	public boolean isCurrent() {
		return !pool.isRetired();
	}

	/**
	 * Try to borrow from the pool you chose, even if the cluster has rotated since then. Use this when
	 * you can defer a job if another caller took the last place. A cold pool can still create an object.
	 *
	 * @return an object to release or invalidate, or empty when the selected pool is full
	 * @throws TimeoutException if the acquisition budget expires, including preparation
	 * @throws IllegalStateException if the selection has retired
	 * @throws InterruptedException if interrupted
	 */
	@NotNull
	public Optional<PoolableObject<T>> tryClaim(@NotNull final ClaimOptions options) throws InterruptedException, TimeoutException {
		return tryClaimWithContext(requireNonNull(options, "options").start());
	}

	/**
	 * Continue a timed acquisition started by an outer layer. The same rules as {@link #tryClaim(ClaimOptions)}
	 * apply. The cluster can shorten the remaining budget and the original cancellation control stays active.
	 *
	 * @return the borrowed object, or empty when the pool is full
	 * @throws TimeoutException if the acquisition budget expires
	 * @throws InterruptedException if interrupted
	 */
	@NotNull
	public Optional<PoolableObject<T>> tryClaimWithContext(@NotNull final AllocationContext context)
			throws InterruptedException, TimeoutException {
		return pool.tryClaim(ClaimBudget.applyClusterTimeout(requireNonNull(context, "context"), claimTimeout));
	}

	/**
	 * Wait until this destination has room without borrowing an object. Say you also need a permit from a service.
	 * You can give that permit back while waiting and request it again before the next {@link #tryClaim(ClaimOptions)}.
	 * Another caller can still get there first. Each call starts a separate wait capped by the cluster's timeout.
	 *
	 * @return true if room was observed, false when the wait expires or a zero-wait cluster is full
	 * @throws IllegalStateException if the selected registration retires
	 * @throws InterruptedException if interrupted
	 */
	public boolean awaitCapacity(@NotNull final ClaimOptions options) throws InterruptedException {
		return pool.awaitCapacity(ClaimBudget.applyClusterTimeout(requireNonNull(options, "options").start(), claimTimeout));
	}

	/** Returns the original key, without initializing the pool or allocating a resource. */
	public PoolKey getPoolKey() {
		return pool.getPoolKey();
	}

	/** Claims from this registration with its configured timeout; selection is not repeated. */
	@Nullable
	public PoolableObject<T> claim() throws InterruptedException {
		return pool.claim(claimTimeout);
	}

	/**
	 * Claims from this registration with a fresh acquisition budget, capped by any positive cluster timeout.
	 * A zero cluster wait tries once for an available place and still allows time for resource preparation.
	 * Time spent selecting or doing application work between selection and this call is not part of that budget.
	 * Supply your remaining time here when selection and acquisition must fit one application deadline.
	 * Returns null on timeout; cancellation throws {@link java.util.concurrent.CancellationException}.
	 * Cancellation affects this claim only and does not revoke a resource already handed to its caller.
	 */
	@Nullable
	public PoolableObject<T> claim(@NotNull final ClaimOptions options) throws InterruptedException {
		return claimWithContext(requireNonNull(options, "options").start());
	}

	/**
	 * Continues a claim that another integration layer already started, without changing its identity or restarting
	 * its timeout. The configured pool timeout can only shorten the budget. Selection stays pinned to this original
	 * registration, including when another pool has since been registered with the same key.
	 *
	 * @return the borrowed resource, or {@code null} when the remaining budget expires
	 * @since 4.3.0
	 */
	@Nullable
	public PoolableObject<T> claimWithContext(@NotNull final AllocationContext context) throws InterruptedException {
		final AllocationContext limited = ClaimBudget.applyClusterTimeout(requireNonNull(context, "context"), claimTimeout);
		return ClaimBudget.active(limited) ? pool.claim(limited) : null;
	}
}
