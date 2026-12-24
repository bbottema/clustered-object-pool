package org.bbottema.clusteredobjectpool.core;

import org.bbottema.clusteredobjectpool.util.CompositeFuturesAsFutureTask;

import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

/** Lets shutdown include a pool whose allocator factory is still running, without creating another worker. */
final class DeferredPoolShutdown extends CompletableFuture<Void> {

	void awaitDisposal(final Future<Void> completion) {
		// Older pools returned a plain Future. Only that path needs a helper to wait for disposal.
		final CompletableFuture<?> stage = completion instanceof CompletableFuture
				? (CompletableFuture<?>) completion
				: (CompletableFuture<?>) CompositeFuturesAsFutureTask.ofFutures(Collections.singletonList(completion));
		stage.whenComplete((ignored, failure) -> {
			if (failure == null) {
				complete(null);
			} else {
				completeExceptionally(failure);
			}
		});
	}

	@Override
	public boolean cancel(final boolean mayInterruptIfRunning) {
		return false;
	}
}
