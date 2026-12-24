package org.bbottema.clusteredobjectpool.core;

import java.util.concurrent.locks.ReentrantLock;

/**
 * The cluster map and all its member maps share this short bookkeeping lock. A key callback can
 * safely look up a member while a different thread wants to retire its cluster. With separate locks
 * those two calls could acquire the maps in opposite order.
 *
 * Only key methods can call application code under this lock. Reject a nested change before it
 * can start a worker, change the strategy order or retire a registration halfway through insertion.
 */
final class RegistryLock extends ReentrantLock {
	private static final long serialVersionUID = 1L;

	void requireIndependentChange() {
		if (isHeldByCurrentThread()) {
			throw new IllegalStateException("A key's hashCode or equals cannot change the registry that is comparing it");
		}
	}
}
