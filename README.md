[![APACHE v2 License](https://img.shields.io/badge/license-apachev2-blue.svg?style=flat)](LICENSE-2.0.txt) 
[![Latest Release](https://img.shields.io/maven-central/v/com.github.bbottema/clustered-object-pool.svg?style=flat)](http://search.maven.org/#search%7Cgav%7C1%7Cg%3A%22com.github.bbottema%22%20AND%20a%3A%22clustered-object-pool%22) 
[![Javadocs](https://img.shields.io/badge/javadoc-5.2.0-brightgreen.svg?color=brightgreen)](https://www.javadoc.io/doc/com.github.bbottema/clustered-object-pool)
[![Codacy](https://img.shields.io/codacy/grade/7a0dc698534d4c9eb459709f7c3fbfe5.svg?style=flat)](https://www.codacy.com/app/b-bottema/clustered-object-pool)

# clustered-object-pool

clustered-object-pool is a lightweight generic clustering object pool, building on generic-object-pool and adding
keyed clustered pools.

## Setup

Maven Dependency Setup

```xml
<dependency>
	<groupId>com.github.bbottema</groupId>
	<artifactId>clustered-object-pool</artifactId>
	<version>5.2.0</version>
</dependency>
```

For JPMS applications, the published JAR declares the stable automatic module name
`org.bbottema.clusteredobjectpool`.

## Release Notes

5.2.0 (24 December 2026)

- [#39](https://github.com/bbottema/clustered-object-pool/issues/39) adds immediate selection and borrowing, plus a way to wait at a selected registration without taking a resource.

- Choose how each pool creates its maintenance workers with `ClusterConfig.builder().threadFactory(...)`.
- Retirement follows physical disposal through late initialization and cancellation of an individual shutdown view.
- Uses [Generic Object Pool 2.9.0](https://github.com/bbottema/generic-object-pool/releases/tag/2.9.0). Both retain Java 8 support.


5.1.0 (14 December 2026)

- [#38](https://github.com/bbottema/clustered-object-pool/issues/38) lets applications filter a single destination and wake waiting selectors when an eligible member returns to service. `isCurrent()` checks the identity of a captured registration.
- A cluster claim timeout of zero tries immediately for capacity. Allocation and validation can use the caller's remaining budget. Uses [Generic Object Pool 2.8.0](https://github.com/bbottema/generic-object-pool/releases/tag/2.8.0). Both retain Java 8 support.

5.0.0 (13 December 2026)

- [#35](https://github.com/bbottema/clustered-object-pool/issues/35) makes cluster-wide selection and claims prefer pools with room. If all eligible pools are full, they wait for any of those pools within the configured budget. Claims addressed to a pool and selections already returned retain their destination.
- [#36](https://github.com/bbottema/clustered-object-pool/issues/36) adds capacity checks and subscriptions for dispatchers. See [Choosing among pools with room](#choosing-among-pools-with-room) for an example and upgrade guidance for custom balancers.
- Uses [Generic Object Pool 2.7.0](https://github.com/bbottema/generic-object-pool/releases/tag/2.7.0). Both pools retain Java 8 and their automatic module names.

4.4.0 (15 October 2026)

- [#32](https://github.com/bbottema/clustered-object-pool/issues/32): `removeEmptyCluster(...)` lets long-lived registries forget fully retired clusters and their settings. Await pool shutdown first; active pools and unfinished disposal prevent removal.
- Ordinary pool shutdown still retains configuration for reuse. Explicit removal starts a fresh configuration on later registration and keeps earlier selections retired.
- Existing APIs, Generic Object Pool 2.6.0, Java 8 and automatic module names remain supported.

4.3.0 (12 October 2026)

- [#31](https://github.com/bbottema/clustered-object-pool/issues/31): `selectPoolCandidates(...)` lists the pools your application can consider without borrowing resources. For example, consider another service destination after a connection failure. The immutable list includes each captured registration once; the application decides whether to try another. See [Considering another destination](#considering-another-destination).
- Normal one-pool selection remains unchanged. Only the first candidate advances the shared load-balancing position; alternatives are ordered privately. The caller still owns failure classification and any retry policy.
- `ResourcePoolSelection.claimWithContext(...)` continues an acquisition started by another integration layer, preserving its identity, cancellation and elapsed budget.
- Uses Generic Object Pool 2.6.0. Existing APIs, Java 8 and automatic module names remain supported.

4.2.0 (1 October 2026)

- [#29](https://github.com/bbottema/clustered-object-pool/issues/29): Select a registered pool, finish application work that depends on its key, then borrow a resource from that same registration. Selection does not allocate a resource or reserve capacity.
- Existing combined claim methods, Java 8 support and automatic module names remain unchanged. Both selection and the later claim support the existing cancellation and timeout controls, with separate budgets.

4.1.1 (17 September 2026)

- [#27](https://github.com/bbottema/clustered-object-pool/issues/27): Update Generic Object Pool to [2.5.1](https://github.com/bbottema/generic-object-pool/releases/tag/2.5.1), fixing creation-age and last-allocation policies with matching thresholds or randomized bounds so combined policies retain both rules and keep separate expiry state ([upstream #24](https://github.com/bbottema/generic-object-pool/issues/24)).
- Matching configurations of the same policy type remain equal. Existing clustered APIs, Java 8 support and automatic module names remain unchanged.

4.0.1

- [#6](https://github.com/bbottema/clustered-object-pool/issues/6): Added cluster-specific Java configuration so each cluster key can define its own pool defaults, claim timeout, and load-balancing strategy.

## Usage

This library builds on top of [generic-object-pool](https://github.com/bbottema/generic-object-pool), which means support for eager/lazy loading and auto expiring objects.

There are a couple of scenario's you can solve with clustered-object-pool:
- Have **1 cluster with 1 pool of size 1**. Same as using generic-object-pool directly, where you have one resource, but can share/reuse it among threads.
- Have **1 cluster with 1 pool of size n**. Same as using generic-object-pool directly, where multiple resources are shared/reused among threads.
- Have **1 cluster with n pools of size 1**. If you have one cluster with rotating pools to draw a shareable/reusable object from. Usefull when you want to spread load around different servers.
- Have **1 cluster with n pools of size n**. Same as above, except with multiple objects. For example multiple connections to multiple servers. 
- Have **n clusters ....** Same as all the above except you have dedicated clusters for different purposes. For example a cluster for handling internal mails and a cluster for outgoing mails. 

When creating clusters, you can optionally preregister pools with specific behavior. 
If you don't pools and clusters and pools are created on the fly with the provided defaults.

#### Creating clusters

These examples illustrates this library using SMTP clustering connection pools, 
for which there is actually a dedicated micro library, [smtp-connection-pool](https://github.com/simple-java-mail/smtp-connection-pool)

```java
// basic pool with no eager loading and no expiry policy and default round robin pool rotation
ClusterConfig<UUID, Session, Transport> clusterConfig = ClusterConfig.<UUID, Session, Transport>builder()
    .allocatorFactory(allocatorFactory)
    .defaultMaxPoolSize(defaultMaxPoolSize)
    .build();

ResourceClusters<UUID, Session, Transport> clusters = new ResourceClusters<>(clusterConfig);

UUID keyCluster1 = UUID.randomUUID();

// claim from cluster, blocking until a resource becomes available
PoolableObject<Transport> resource = clusters.claimResourceFromCluster(keyCluster1);
// claim from specific pool, blocking until a resource becomes available
PoolableObject<Transport> resource = clusters.claimResourceFromPool(new ResourceClusterAndPoolKey<>(keyCluster1, SessionToServerA));

// above cluster and pools are created on the fly
```

#### Customizing pools

```java
// the following has the same behavior as not preregistering and registering on the fly when claiming resources
// it simply uses the global defaults
clusters.registerResourcePool(new ResourceClusterAndPoolKey<>(keyCluster1, SessionForServerA));
clusters.registerResourcePool(new ResourceClusterAndPoolKey<>(keyCluster1, SessionForServerB));

// but you can also change individual pool behavior (enabling all the aforementioned scenario's):
clusters.registerResourcePool(new ResourceClusterAndPoolKey<>(keyCluster1, SessionForServerA),
    new SpreadedTimeoutSinceLastAllocationExpirationPolicy(5, 10, TimeUnit.SECONDS),
    10, // core pool size, which means eagerly loading
    20); // max pool size
clusters.registerResourcePool(new ResourceClusterAndPoolKey<>(keyCluster1, SessionForServerB));
````

The above example creates clusters and pools on the fly as resources are claimed with the appropriate keys, 
except for serverA in cluster1: for this server, 10 connections are preloaded with 10 max connections allowed at
busy times and with auto expiring connections, disconnection spreading between 5 to 10 seconds after a connection was last used.

#### Customizing clusters

```java
ClusterConfig<UUID, Session, Transport> constrainedClusterConfig = ClusterConfig.<UUID, Session, Transport>builder()
    .allocatorFactory(allocatorFactory)
    .defaultCorePoolSize(0)
    .defaultMaxPoolSize(1)
    .claimTimeout(new Timeout(30, TimeUnit.SECONDS))
    .loadBalancingStrategy(new RandomAccessLoadBalancing<>())
    .build();

clusters.registerResourceCluster(keyCluster2, constrainedClusterConfig);
clusters.registerResourcePool(new ResourceClusterAndPoolKey<>(keyCluster2, SessionForServerA));
```

Pools registered for `keyCluster2` now use the cluster-specific defaults. Other clusters still use the global defaults from the `ResourceClusters` constructor unless they are registered with their own config.

#### Choosing the maintenance threads

If your service needs a particular context class loader or recognizable worker names, supply a
`ThreadFactory` when you build the registry or configure a cluster. The pool asks for two fresh,
unstarted threads when a registration is initialized. This also applies when the first claim
creates the pool. A cluster with no factory uses the registry's factory and ultimately the
default from Generic Object Pool.

```java
ThreadFactory defaults = Executors.defaultThreadFactory();
ClusterConfig<UUID, Session, Transport> config = ClusterConfig.<UUID, Session, Transport>builder()
    .allocatorFactory(allocatorFactory)
    .defaultMaxPoolSize(4)
    .defaultExpirationPolicy(resource -> false)
    .threadFactory(task -> {
        Thread worker = defaults.newThread(task);
        worker.setName("mail-pool-" + worker.getName());
        return worker;
    })
    .build();
```

One worker maintains the configured core size. The other expires and disposes resources.
Calls to borrow a resource still prepare it on the requesting thread.
An allocator or thread factory that tries to borrow from the very pool it is creating gets
an `IllegalStateException`. Finish creating the pool first. Other callers can still wait for it.

If a caller cancels after registering a key but before creating the pool, a later caller can
finish creating it. Returning a resource wakes selectors whichever caller created the pool.
If creation fails, you can register the key again.

Keep cluster and pool keys stable. During a lookup, a key's `hashCode()` or `equals()` may inspect the
registry. Looking up an existing pool by its address is safe. Registering, removing, selecting through the
load balancer, claiming or shutting down from a key callback on that same registry throws
`IllegalStateException` before it changes membership. This keeps a pool from disappearing while its
workers are starting. Independent registries are unaffected.

#### Optional cancellation and an acquisition budget

A stopped job can stop waiting for a resource without shutting down shared pools. Keep one control in the job and
pass immutable options to its worker:

```java
ClaimControl claimControl = new ClaimControl();
ClaimOptions options = ClaimOptions.withTimeout(30, TimeUnit.SECONDS)
    .withClaimControl(claimControl);

// On the worker; this call still blocks normally.
PoolableObject<Transport> resource = clusters.claimResourceFromPool(
    new ResourceClusterAndPoolKey<>(keyCluster1, SessionForServerA), options);
// Or: clusters.claimResourceFromCluster(keyCluster1, options).
// Matching-only: clusters.claimMatchingResourceFromPool(key, predicate, options).

// From the job's stop handler on another thread:
claimControl.requestCancellation();
```

Creating a control does not cancel anything. An explicit request produces `CancellationException`, an expired budget
returns `null`, and thread interruption remains `InterruptedException`. Release or invalidate a returned resource as
usual: cancellation of acquisition does not revoke it after handoff.

One monotonic budget covers registration, selection, waiting and resource preparation. A positive cluster claim
timeout can shorten that budget. If the cluster's `claimTimeout` is zero, a caller tries once for an available
place. When one is available, the caller's remaining budget still covers allocation or validation.
`ClaimOptions.withTimeout(0, SECONDS)` expires immediately, even if a place is available.
Matching never creates a cluster, registers a pool or initializes an unfinished registration.

Factories and load-balancing callbacks still run on the calling thread. Library-owned lock waits are cancellable;
arbitrary application callbacks need cooperation and may outlast the budget. Load-balancing callbacks remain
serialized, separately from registry bookkeeping. Once a shared pool's initialization has begun, it belongs to the
pool, not its first caller: cancelling that caller does not remove a neighbour's registration or core resources.
Shutdown tracks late initialization and its disposal; registrations made after retirement are new work.

Allocator factories are unchanged. An allocator can optionally override `allocate(AllocationContext)` and
`allocateForReuse(resource, AllocationContext)` to observe the same request and remaining budget. See
[Generic Object Pool's cancellation and cleanup contract](https://github.com/bbottema/generic-object-pool/tree/2.5.0#optional-cancellation-and-a-total-acquisition-budget)
for cooperative abort hooks and `getDisposalCompletion()`.

#### Idle maintenance

```java
PoolableObject<Transport> resource = clusters.claimMatchingResourceFromPool(
    new ResourceClusterAndPoolKey<>(keyCluster1, SessionForServerA),
    poolable -> poolable.idleAgeMs() >= TimeUnit.MINUTES.toMillis(5),
    new Timeout(1, TimeUnit.SECONDS));

if (resource != null) {
    try {
        keepAlive(resource.getAllocatedObject());
        resource.release();
    } catch (Exception e) {
        resource.invalidate();
    }
}
```

`claimMatchingResourceFromPool` only claims from an already registered pool and does not create new pools or resources.
The predicate is evaluated while the underlying pool claim lock is held, so keep it fast and side-effect free.

#### Providing objects for the clustered pools

Normally you would provide an Allocator to the underlying generic-object-pool, now you provide an AllocatorFactory for
when a new pool is being created.

For SMTP connections, here's a possible implementation:

```java
class TransportAllocatorFactory implements AllocatorFactory<UUID, Session, Transport> {
	@Override
	public Allocator<Transport> create(ResourceKey<UUID, Session> resourceKey) {
		return new TransportAllocator(resourceKey.getClusterKey(), resourceKey.getPoolKey());
	}
}

class TransportAllocator extends Allocator<Transport> {

	private static final Logger LOGGER = getLogger(TransportAllocator.class);

	private final Session session;

	TransportAllocator(final UUID clusterKey, final Session session) {
		this.session = session;
	}

	@Override
	public Transport allocate() {
		LOGGER.trace("opening transport connection...");
		try {
			return session.getTransport();
		} catch (NoSuchProviderException e) {
			throw new RuntimeException("unable to get transport from session", e);
		}
	}
	
	@Override
	public void deallocate(Transport transport) {
		LOGGER.trace("closing transport...");
		try {
			transport.close();
		} catch (MessagingException e) {
			throw new RuntimeException("error closing transport connection", e);
		}
	}
}
```
Now each time a specific pool created -either by claiming for it or pre-registering-, this factory is invoked
with the respective resource key, containing both the cluster key and pool key (the Session instance representing the server).

#### Load balancing strategies

By default, load is balanced round robin, but you can easily use a different strategy. For example, to use the provided random balancer instead:

```java
ClusterConfig<UUID, Session, Transport> clusterConfig = ClusterConfig.<UUID, Session, Transport>builder()
    .loadBalancingStrategy(new RandomAccessLoadBalancing())
    .(..)
    .build();
```

The following balancing strategies are provided by default:
- RoundRobinLoadBalancing
- RandomAccessLoadBalancing

#### Choosing among pools with room

If A is full while B has twenty places free, a cluster claim can go to B straight away. When every pool is full,
the caller waits for any member to make room. Rechecking uses the remaining budget. A claim addressed to A or a
selection already returned for A stays with A, even if a replacement later registers the same key.

```java
try (CapacitySubscription changes = clusters.onCapacityChange("orders", dispatcher::wakeUp)) {
    if (clusters.hasCapacity("orders")) {
        dispatcher.wakeUp();
    }
    dispatcher.runUntilStopped();
}
```

Your dispatcher can recheck on wake-up. A check leaves the balancing position untouched and reserves nothing.
Close the subscription before removing a cluster.

#### Choosing from the pools your application permits

Say one pool is full and the other is undergoing maintenance. Once the second pool comes back, the caller
can use it straight away if you tell the cluster that the list of permitted pools has changed.

```java
Set<String> inService = ConcurrentHashMap.newKeySet();
inService.add("A");
Runnable reconsider = clusters.eligibilitySignal("orders");

// On the selection thread, wait up to ten seconds for a permitted pool with room.
ResourcePoolSelection<String, Connection> selected = clusters.selectPoolFromCluster(
    "orders", ClaimOptions.withTimeout(10, SECONDS), inService::contains);

// On another thread, once maintenance ends
inService.add("B");
reconsider.run();
```

Capture the signal from the registered cluster before starting selection. Running it wakes waiting selectors
to check their own predicates again. The original deadlines continue running. Capacity listeners only hear about
changes in the pool itself. Obtain another signal if you remove and recreate the cluster.

Single selection throws `IllegalStateException` if the predicate excludes every member. The candidate-list method
still returns all registrations so the application can account for each one. The predicate controls its first choice.
Keep this check quick because it runs under the load-balancing lock.

**Upgrading from 4.x.** The collection supplied to `cycle` can contain just the available members, even a single
member. Override `cycleAvailable` to consult full membership if your strategy gives a member a particular role.
If you call `selectPoolFromCluster` or `selectPoolCandidates` before preparing destination-specific work, allow
selection itself to wait for capacity and handle a timeout.

For example, give the primary half the traffic when it has room and divide the rest among the peers.
When the primary is busy, choose uniformly among the available peers.

```java
public final class PrimaryServerLoadBalancing<T> implements LoadBalancingStrategy<T, List<T>> {
    public List<T> createCollectionForCycling() {
        return new ArrayList<>();
    }

    public T cycle(List<T> items) {
        return items.get(ThreadLocalRandom.current().nextInt(items.size()));
    }

    public T cycleAvailable(List<T> members, List<T> available) {
        T primary = members.get(0);
        if (!available.contains(primary)) {
            return cycle(available);
        }
        if (available.size() == 1 || ThreadLocalRandom.current().nextBoolean()) {
            return primary;
        }
        List<T> peers = new ArrayList<>(available);
        peers.remove(primary);
        return cycle(peers);
    }
}
```

The example preserves registration order. A strategy that rotates its list should track primary identity independently.
Use `selectPoolCandidates(key, options, eligible)` to choose the first candidate from eligible members. The returned list
also preserves other registrations for caller-owned recovery. If none qualify, inspect that list before deciding what
to do. See [#35](https://github.com/bbottema/clustered-object-pool/issues/35) and [#36](https://github.com/bbottema/clustered-object-pool/issues/36).

## Shutting down

```java
Future<Void> one = clusters.shutdownPool(poolKey);
Future<?> all = clusters.shutDown();
all.get(); // includes the pool already retiring
```

Return outstanding resources before waiting. A shutdown view includes unfinished initialization
and disposal. Cancelling one view leaves the other callers and the retirement bookkeeping intact.

Shutdown keeps empty clusters and their settings available for reuse. If your application creates many short-lived
clusters, explicitly forget an unused cluster after its pools have finished shutting down:

```java
clusters.shutdownPool(poolKey).get();
boolean removed = clusters.removeEmptyCluster(clusterKey);
```

`removeEmptyCluster` returns `false` if another pool is still registered or being disposed of; it never closes an active
pool or waits for it. When it returns `true`, neither the cluster nor its settings remain in the registry. Registering the
same cluster key later starts afresh; previously captured selections cannot borrow from that replacement.

## Selecting before claiming

Usually, `claimResourceFromCluster(...)` selects a pool and borrows a resource in one call. You can now separate those steps when
your application needs to know the destination before doing other work, such as loading configuration for the selected pool.
Select first, do that work, then claim when ready. No resource is held on your behalf in between.

This example shows acquisition only. `prepareForDestination(...)` represents your application's work, not a pool-library method:

```java
ResourcePoolSelection<String, Connection> selected = clusters.selectPoolFromCluster("cluster", claimOptions);
if (selected == null) {
    throw new TimeoutException("Timed out selecting a pool");
}
prepareForDestination(selected.getPoolKey());
PoolableObject<Connection> resource = selected.claim(claimOptions);
if (resource == null) {
    throw new TimeoutException("Timed out acquiring a resource from the selected pool");
}
// Use, release or invalidate resource as before.
```

Register the pools first. Selection uses the load balancer to choose a pool with room. It can wait if they are all
full. Selection itself allocates no resources.
Check for `null` on timeout, as with ordinary clustered claims. Addressed selection is available through `selectPool(key, claimOptions)`.
The selection stays bound to that registration: shutting it down makes later claims fail, even if its key is registered again.
If you look up application settings by key, `selected.isCurrent()` lets you detect a registration retired during that lookup.
Retirement can still happen between the check and the claim.

If another integration layer has already started the acquisition budget, use `selected.claimWithContext(context)`.
It preserves `context.getClaimIdentity()`, cancellation and elapsed time while applying the cluster's wait limit.
For example, an allocator callback can use that identity to find the caller's metrics or tracing context.
Do not start another context for the same claim; start a fresh one for an independent claim. Existing `claim(options)`
still starts its budget at the call, and a pinned selection never redirects to a replacement registration.
It reserves no capacity, keeps no pool alive, and does not need closing. The claimed resource still needs release or invalidation.
The pool does not perform or manage your intervening work. If you are ready to borrow immediately, keep using the combined claim method.

Selection and acquisition each start a timeout budget capped by any positive cluster timeout. Time spent between them is application
work. Supply the remaining application deadline when claiming if both operations must share one total deadline.
The combined claim can reconsider another pool if capacity disappears between selection and acquisition. See [#29](https://github.com/bbottema/clustered-object-pool/issues/29).

## Keep a job moving when its preferred cluster is busy

Imagine a renderer that already has a worker. Between frames it can move to a faster cluster.
Waiting for another renderer to finish while holding a worker can leave both jobs stuck.
Try the faster cluster once and keep working on the current worker if it has no room.

```java
ClaimOptions budget = ClaimOptions.withTimeout(2, SECONDS);
Optional<ResourcePoolSelection<String, Renderer>> choice = clusters.trySelectPoolFromCluster("fast", budget);
if (choice.isPresent()) {
    ResourcePoolSelection<String, Renderer> selected = choice.get();
    Optional<PoolableObject<Renderer>> worker = selected.tryClaim(budget);
    if (worker.isPresent()) {
        PoolableObject<Renderer> lease = worker.get();
        try {
            lease.getAllocatedObject().render(frame);
        } finally {
            lease.release();
        }
        return;
    }
}
currentWorker.render(frame);
```

The cluster uses its existing strategy among members with room. You can pass a predicate as the third
argument to restrict the choice. An empty selection means every member was busy or excluded.
A selection leaves the place open, so the claim can also be empty. Neither step waits for another borrower.
Each has its own budget. Checking the cluster, opening a worker and validating an idle worker still take
time. Expiry throws `java.util.concurrent.TimeoutException`. Cancellation and setup errors propagate.

If you need to stay with one destination, `selected.awaitCapacity(remaining)` waits for room there
without taking a worker. For example, release an external permit, wait for room, then reacquire the permit
before trying again. A true result promises no priority. Pass the time left in your job to each step.
Replacing the pool under the same name leaves the original selection retired.

## Considering another destination

Use `selectPoolCandidates(...)` when your application needs a list of destinations it can consider rather than just one.
For example, a service client might try another destination if opening a connection fails. The pool supplies the ordering;
your application still decides which failures permit moving on. It does not retry your requests.

Like the single-selection API, this requires already registered pools. This example selects the list, inspects the first
destination, then borrows from it. `prepareForDestination(...)` is application code, not a library method:

```java
List<ResourcePoolSelection<String, Connection>> candidates = clusters.selectPoolCandidates("cluster", claimOptions);
if (candidates == null) {
    throw new TimeoutException("Timed out selecting destinations");
}

ResourcePoolSelection<String, Connection> selected = candidates.get(0);
prepareForDestination(selected.getPoolKey());
PoolableObject<Connection> resource = selected.claim(claimOptions);
if (resource == null) {
    throw new TimeoutException("Timed out borrowing from the selected pool");
}
// Use, release or invalidate resource as before.
```

If acquisition fails in a way your application knows permits another destination, consider the next selection from this
same list. Do not automatically move on for every exception: normal waiting for a busy pool, cancellation and an expired
application deadline are different from a failed service. Once application work begins, deciding whether to repeat that
work is also your responsibility.

The returned list is immutable and contains each captured registration once. The first is chosen from the available
members, and busy alternatives follow those with room. Ordering alternatives leaves the shared balancing position alone. Pools
registered later do not appear in the list. Re-registering a key does not redirect an old selection to the new pool.

Capturing this list neither initializes pools nor borrows resources or reserves capacity. Selections do not need closing;
resources claimed from them still need release or invalidation. Selection and each claim have separate timeout budgets,
so pass your remaining application budget when claiming if the complete operation has one deadline.
Candidate lists were introduced in 4.3.0; see [#31](https://github.com/bbottema/clustered-object-pool/issues/31).
