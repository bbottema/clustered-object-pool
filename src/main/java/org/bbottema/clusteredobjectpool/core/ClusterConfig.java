package org.bbottema.clusteredobjectpool.core;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Value;
import org.bbottema.clusteredobjectpool.core.api.AllocatorFactory;
import org.bbottema.clusteredobjectpool.core.api.LoadBalancingStrategy;
import org.bbottema.clusteredobjectpool.cyclingstrategies.RoundRobinLoadBalancing;
import org.bbottema.genericobjectpool.ExpirationPolicy;
import org.bbottema.genericobjectpool.util.ForeverTimeout;
import org.bbottema.genericobjectpool.util.Timeout;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.ThreadFactory;

/**
 * @param <ClusterKey> See {@link ResourceClusters}.
 * @param <PoolKey> See {@link ResourceClusters}.
 * @param <T>       See {@link ResourceClusters}.
 */
@Value
@Builder
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@SuppressFBWarnings(justification = "Generated code")
public class ClusterConfig<ClusterKey, PoolKey, T> {
    
    /**
     * Produces allocators for when generic-object-pool expands an object pool. For example to obtain a new {@code Transport} connection for {@code PoolKey} Session.
     */
    @NotNull private final AllocatorFactory<ClusterKey, PoolKey, T> allocatorFactory;
    /**
     * Supply a factory to name the maintenance threads or choose their context class loader.
     * Each new pool asks for two fresh, unstarted threads during initialization. A cluster with
     * no factory uses the registry's factory, falling back to the generic pool's default.
     * The pool is still being built during this call. A recursive claim on that same registration
     * throws {@link IllegalStateException}.
     */
    @Nullable private final ThreadFactory threadFactory;
    /**
     * Default expiration policy (generic-object-pool parameter) to use if a specific one is not provided when registering a new resource pool.
     */
    @NotNull private final ExpirationPolicy<T> defaultExpirationPolicy;
    /**
     * Default max resource pool size (generic-object-pool parameter) to use if a specific one is not provided when registering a new resource pool.
     * <p>
     * Defaults to {@value}.
     */
    @Builder.Default
    private final int defaultMaxPoolSize = 0;
    /**
     * Default core resource pool size to use if a specific one is not provided when registering a new resource pool.
     * <p>
     * Defaults to {@value}.
     */
    @Builder.Default
    private final int defaultCorePoolSize = 0;
    /**
     * How long a caller can wait for room in the cluster. By default callers may wait indefinitely.
     * Set zero to try once for a place and still allow an available resource to be prepared.
     * A positive limit also caps the caller's controlled acquisition budget, including preparation.
     */
    @Builder.Default
    @NotNull private final Timeout claimTimeout = ForeverTimeout.WAIT_FOREVER;
    /**
     *  Strategy for choosing which resource pool (for example connections to a specific server) in a cluster (of servers) to utilize.
     *  Defaults to {@link RoundRobinLoadBalancing}.
     */
    @Builder.Default
    @NotNull private final LoadBalancingStrategy loadBalancingStrategy = new RoundRobinLoadBalancing();
}
