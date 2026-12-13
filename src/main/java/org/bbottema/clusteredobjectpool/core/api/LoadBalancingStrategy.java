package org.bbottema.clusteredobjectpool.core.api;

import org.jetbrains.annotations.NotNull;

import java.util.Collection;
import java.util.List;

/**
 * Strategy for choosing which resource pool (for example connections to a specific server)
 * in a cluster (of servers) to utilize.
 */
public interface LoadBalancingStrategy<T, C extends Collection<T>> {
    /**
     * @return Any collection that best supports this cycling strategy. <br>
     * For example a LinkedList to return a Queue, used return items in a FIFO fashion.
     */
    @NotNull C createCollectionForCycling();

    /**
     * @return The next item in the given collection, according to this strategy.
     */
    @NotNull T cycle(@NotNull C items);

    /**
     * Choose from the pools that have room right now. Existing strategies receive the available collection
     * through {@link #cycle(Collection)}. Override this method when the original membership matters, for example
     * when the first server always has a special role. The full list is read-only. Return an available member.
     */
    @NotNull
    default T cycleAvailable(@NotNull final List<T> members, @NotNull final C available) {
        return cycle(available);
    }
}