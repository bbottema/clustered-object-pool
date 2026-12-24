package org.bbottema.clusteredobjectpool.util;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;

import static java.util.concurrent.Executors.defaultThreadFactory;
import static java.util.concurrent.Executors.newSingleThreadExecutor;

public class CompositeFuturesAsFutureTask extends FutureTask<Void> {

	public static Future<Void> ofFutures(final List<Future<Void>> futures) {
		return ofFutures(futures, new Runnable() {
			@Override
			public void run() {
				// no-op
			}
		});
	}

	/**
	 * Run the completion once every input settles, including after failure. With completion stages this can
	 * happen on the last pool worker or on the caller if everything has already finished. Keep the action
	 * brief. Cancelling the returned view leaves the completion action responsible for cleanup.
	 */
	public static Future<Void> ofFutures(final List<Future<Void>> futures, final Runnable completion) {
		final List<Future<Void>> inputs = new ArrayList<>(futures);
		final CompositeFuturesAsFutureTask task = new CompositeFuturesAsFutureTask(inputs, completion);
		if (inputs.stream().allMatch(CompletableFuture.class::isInstance)) {
			// Pool retirement must work even when the caller can no longer create a thread.
			CompletableFuture.allOf(inputs.toArray(new CompletableFuture<?>[0]))
					.whenComplete((ignored, failure) -> task.run());
		} else {
			// Legacy callers can supply arbitrary Future implementations that only support waiting.
			final ExecutorService worker = newSingleThreadExecutor(defaultThreadFactory());
			try {
				worker.execute(task);
			} finally {
				worker.shutdown();
			}
		}
		return task.result;
	}

	private final CompletableFuture<Void> result = new CompletableFuture<>();

	@Override
	protected void done() {
		try {
			get();
			result.complete(null);
		} catch (ExecutionException failure) {
			result.completeExceptionally(failure.getCause());
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			result.completeExceptionally(interrupted);
		}
	}

	private CompositeFuturesAsFutureTask(final List<Future<Void>> futures, final Runnable completion) {
		super(new Callable<Void>() {
			@Override
			public Void call() throws ExecutionException, InterruptedException {
				final ExecutionException failure = awaitEveryCompletion(futures);
				try {
					completion.run();
				} catch (RuntimeException cleanupFailure) {
					if (failure == null) {
						throw cleanupFailure;
					}
					failure.addSuppressed(cleanupFailure);
				}
				if (failure != null) {
					throw failure;
				}
				return null;
			}
		});
	}

	/** A failed pool must not make shutdown forget other pools whose cleanup is still running. */
	private static ExecutionException awaitEveryCompletion(final List<Future<Void>> futures) throws InterruptedException {
		ExecutionException firstFailure = null;
		for (final Future<Void> future : futures) {
			try {
				future.get();
			} catch (ExecutionException | CancellationException failure) {
				if (firstFailure == null) {
					firstFailure = failure instanceof ExecutionException ? (ExecutionException) failure : new ExecutionException(failure);
				} else if (failure != firstFailure) {
					firstFailure.addSuppressed(failure);
				}
			}
		}
		return firstFailure;
	}
}
