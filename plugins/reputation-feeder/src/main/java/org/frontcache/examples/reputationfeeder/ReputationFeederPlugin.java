/*
 * Copyright 2018 Eternita
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.frontcache.examples.reputationfeeder;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.DoubleSupplier;
import java.util.function.UnaryOperator;

import org.frontcache.io.ActionResponse;
import org.frontcache.plugin.FrontcachePlugin;
import org.frontcache.plugin.ManagementAction;
import org.frontcache.plugin.ManagementRequest;
import org.frontcache.plugin.PluginConfigException;
import org.frontcache.plugin.PluginContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;

/**
 * Reputation feeder: keeps address lists under {@code conf/lists/} current from published sources - Tor exits, the
 * Spamhaus DROP lists, AWS's, Google Cloud's and Azure's ranges, or any list in a format it reads - for rules such as
 *
 * <pre>
 * drop      | client-ip:@lists/spamhaus-drop.txt             | reject:403
 * dc-search | client-ip:@lists/datacenter.txt ; uri~^/search | pace:6/1m else reject:429 Crawl slower
 * </pre>
 *
 * It decides nothing: it fetches on {@code PluginContext.scheduler()} and writes through
 * {@code PluginContext.writeList}; the core's {@code client-ip:} rule decides.
 *
 * <p><b>These lists are read by rules that refuse or slow people, so every failure here ends with fewer addresses on a
 * list, never with more and never with stale ones:</b>
 * <ul>
 * <li>a result that is not what the feed publishes - another shape, an entry that is not an address, too few or too
 *     many blocks, a block too wide or in private space - is refused whole, and the feed keeps its last good one;</li>
 * <li>a feed its publisher has not confirmed for {@code max-age} leaves its list;</li>
 * <li>at shutdown every list the plugin keeps is emptied, and written again from the plugin's data directory at the
 *     next start - a node started without the plugin enforces no list nobody refreshes;</li>
 * <li>without a config there is no feed: nothing is fetched and no file written.</li>
 * </ul>
 * A list is the union of the feeds that name it, a feed with nothing (yet, or any more) contributing nothing.
 *
 * <p>Management actions: {@code reputation-feeder-status}, {@code reputation-feeder-refresh[&feed=<name>]}
 * (write-gated) to fetch now - never sooner after the last attempt than the publisher allows - and
 * {@code reputation-feeder-lookup&address=<ip>}: which feeds and lists hold an address. Meters:
 * {@code frontcache_reputation_feed_*} per feed and {@code frontcache_reputation_list_*} per list.
 *
 * <p><b>An expired feed changes what the node enforces, so the node is told</b> ({@link NodeHealth}, a 2.16.0 node's
 * {@code PluginContext.reportHealth}): while a feed is expired the plugin is {@code degraded} on the console's Plugins
 * screen and in a {@code plugin.state} event, and {@code started} again once every feed is confirmed. On an older
 * node the log, the status and the meters say it.
 */
public final class ReputationFeederPlugin implements FrontcachePlugin {

	static final String STATUS = "reputation-feeder-status";
	static final String REFRESH = "reputation-feeder-refresh";
	static final String LOOKUP = "reputation-feeder-lookup";

	/** A page that links to a feed's file (Azure's) is HTML, and small. */
	static final int PAGE_MAX_BYTES = 2 * 1024 * 1024;
	/** The blocks of one feed a lookup names for an address - a list may hold a block inside another. */
	static final int LOOKUP_BLOCKS = 5;

	/** How often feeds are looked at for expiry, and a list that could not be written is tried again. */
	static final Duration SWEEP = Duration.ofMinutes(1);
	/** An expired feed is logged at once, and again this often while it lasts. */
	static final Duration RELOG = Duration.ofMinutes(10);
	/** A feed never fetched is fetched within this - a fleet started together does not arrive in one second. */
	static final Duration FIRST_FETCH_SPREAD = Duration.ofSeconds(60);
	/** A feed that is due is fetched within this share of its {@code every} past the moment. */
	static final double JITTER = 0.10;
	/** {@code PluginContext.writeList}'s limit, the marker line included. */
	static final int MAX_LIST_LINES = 100_000;
	/** The expired feeds a health report names - the node keeps 500 characters of a reason. */
	static final int HEALTH_FEEDS = 3;

	private static final Logger LOG = LoggerFactory.getLogger(ReputationFeederPlugin.class);

	/** What a feed holds and did - kept across reloads, by name. */
	static final class FeedState {
		final ReentrantLock running = new ReentrantLock();
		/** The URL of the last attempt - the publisher's limit on attempts is per URL. */
		volatile String url;
		/** {@link FeederConfig.Feed#shape()} of the result held; a feed of another shape drops it. */
		volatile String shape;
		volatile Instant lastAttempt;
		/** When the publisher last gave, or confirmed, the result held. */
		volatile Instant lastSuccess;
		volatile Instant lastChanged;
		/** The last good result; null with none. */
		volatile List<Block> good;
		volatile List<String> notices = List.of();
		/** What the source says of a block, for a lookup; never written to a list. */
		volatile Map<Block, String> labels = Map.of();
		/** The file a discovered feed's result came from - the same file again is the publisher confirming it. */
		volatile String resource;
		volatile String token;
		volatile String etag;
		volatile String lastModified;
		volatile String lastError;
		volatile int consecutiveFailures;
		/** The result is older than the feed's {@code max-age}: its blocks are off the list. */
		volatile boolean expired;
		volatile Instant expiredLogged;
		final AtomicLong fetched = new AtomicLong();
		final AtomicLong unchanged = new AtomicLong();
		final AtomicLong refused = new AtomicLong();
		final AtomicLong failed = new AtomicLong();
	}

	/** What a list file holds. Guarded by {@link #lists}. */
	static final class ListState {
		int blocks = -1;
		int covered;
		int protectedBlocks;
		String writeError;
		/** The lines last written - a list is written only when they change. */
		String written;
	}

	private final Clock clock;
	private final UnaryOperator<URI> route;
	private final DoubleSupplier random;
	private final NodeHealth nodeHealth;

	/** The lock of what the node was last told - one report per change, in the order the changes happened. */
	private final Object health = new Object();
	private boolean healthSaid;
	private String healthReason;
	private boolean healthUnheard;

	private volatile FeederConfig config = FeederConfig.none();
	private final Map<String, FeedState> states = new ConcurrentHashMap<>();

	/** The lock of everything written under conf/lists, and of {@link #listStates} and {@link #known}. */
	private final Object lists = new Object();
	private final Map<String, ListState> listStates = new HashMap<>();
	/** Every list this plugin wrote and has not emptied for good - kept across restarts, to empty one no feed names. */
	private final Set<String> known = new LinkedHashSet<>();

	// guarded by this
	private volatile PluginContext context;
	private ScheduledExecutorService scheduler;
	private final Map<String, ScheduledFuture<?>> scheduled = new HashMap<>();
	private ScheduledFuture<?> sweep;
	private volatile boolean started;
	private volatile FeedFetcher fetcher;

	private final Object files = new Object();

	/** exporter registry -> its FeederMeters; typed Object so this class loads on a class path without Micrometer */
	private final Map<Object, Object> meters = new java.util.IdentityHashMap<>();
	private boolean metersFailed;

	public ReputationFeederPlugin() {
		// cheap and side-effect free: the node may construct a plugin before any engine exists
		this(Clock.systemUTC(), UnaryOperator.identity(), Math::random);
	}

	/**
	 * For the tests: a clock of their own, the publishers' URLs sent to a server of their own, and no spread.
	 *
	 * @param route  where a feed's URL is really fetched from - the identity on a node
	 * @param random 0 (inclusive) to 1 (exclusive), for the spread of fetches
	 */
	ReputationFeederPlugin(Clock clock, UnaryOperator<URI> route, DoubleSupplier random) {
		this(clock, route, random, new NodeHealth());
	}

	/** @param nodeHealth how the node is told of an expired feed - the tests listen in */
	ReputationFeederPlugin(Clock clock, UnaryOperator<URI> route, DoubleSupplier random, NodeHealth nodeHealth) {
		this.clock = clock;
		this.route = route;
		this.random = random;
		this.nodeHealth = nodeHealth;
	}

	// ---- config ------------------------------------------------------------------------------------------------

	@Override
	public void validateConfig(Config config) throws PluginConfigException {
		FeederConfig.parse(config);
	}

	@Override
	public void configure(Config config) throws PluginConfigException {
		FeederConfig parsed = FeederConfig.parse(config);   // throws before anything is applied
		synchronized (this) {
			this.config = parsed;
			if (started)
				schedule();   // reload-plugin-config while running: the feeds may have changed
		}
	}

	// ---- life cycle --------------------------------------------------------------------------------------------

	@Override
	public synchronized void start(PluginContext context) {
		this.context = context;
		this.scheduler = context.scheduler();
		synchronized (health) {
			healthSaid = false;   // the node forgets a report when a plugin stops: this start says its own
		}
		loadState();
		this.started = true;
		schedule();
	}

	@Override
	public synchronized void stop(boolean shutdown) {
		PluginContext c = context;
		synchronized (lists) {
			started = false;   // under the lock: a fetch still running writes no list after this
			if (shutdown && null != c)
			{
				// a node started later without the plugin must enforce no list nobody refreshes or expires
				Set<String> mine = new LinkedHashSet<>(known);
				mine.addAll(config.lists());
				for (String list : mine)
					empty(c, list, "emptied when the node shut down - written again when the plugin next starts");
			}
		}
		cancel();
		FeedFetcher f = fetcher;
		fetcher = null;
		if (null != f)
			f.close();
		if (null != c)
			saveState();
	}

	/**
	 * Brings the feeds and the lists in line with the config, writes every list from what the feeds hold - before any
	 * fetch - and (re)schedules each feed for when it is due.
	 */
	private void schedule() {
		cancel();
		FeederConfig cfg = config;
		FeedFetcher old = fetcher;
		fetcher = new FeedFetcher(cfg.timeout(), "frontcache-reputation-feeder/" + context.manifest().version());
		if (null != old)
			old.close();

		for (String name : new ArrayList<>(states.keySet()))
			if (null == cfg.feed(name))
			{
				states.remove(name);
				delete(dataFile(name + ".feed"));
			}
		Instant now = clock.instant();
		for (FeederConfig.Feed feed : cfg.feeds())
		{
			FeedState state = states.computeIfAbsent(feed.name(), n -> new FeedState());
			if (null != state.good && !feed.shape().equals(state.shape))
			{
				// another URL, format or filter: what is held is not this feed's result
				forget(state);
				delete(dataFile(feed.name() + ".feed"));
			}
			markExpiry(feed, state, now);
		}

		synchronized (lists) {
			List<String> named = cfg.lists();
			for (String list : new ArrayList<>(known))
				if (!named.contains(list))
				{
					empty(context, list, "no feed of conf/reputation-feeder.conf names this list any more");
					known.remove(list);
				}
			listStates.keySet().retainAll(named);
			for (String list : named)
				rebuild(list);
		}
		saveState();
		reportHealth();   // a restart after a long stop, or a shorter max-age: a feed may be expired before any fetch

		if (null == scheduler)
		{
			if (!cfg.feeds().isEmpty())
				LOG.warn("reputation-feeder: this node offers plugins no scheduler (before 2.13.0) - nothing is fetched");
			syncMeters();
			return;
		}
		syncMeters();
		for (FeederConfig.Feed feed : cfg.feeds())
		{
			FeedState state = states.get(feed.name());
			long spread = (long) (random.getAsDouble() * ((null == state.lastAttempt) ? FIRST_FETCH_SPREAD.toMillis()
					: JITTER * feed.every().toMillis()));
			scheduled.put(feed.name(), scheduler.scheduleWithFixedDelay(() -> run(feed),
					dueIn(feed, state, now).toMillis() + spread, feed.every().toMillis(), TimeUnit.MILLISECONDS));
		}
		if (!cfg.feeds().isEmpty())
			sweep = scheduler.scheduleWithFixedDelay(this::sweep, SWEEP.toMillis(), SWEEP.toMillis(), TimeUnit.MILLISECONDS);
	}

	// ---- meters --------------------------------------------------------------------------------------------------

	/** Possibly before {@link #start}, and once per exporter: the series are per feed and per list of the config. */
	@Override
	public void bindMeters(Object meterRegistry) {
		synchronized (meters) {
			meters.putIfAbsent(meterRegistry, null);
		}
		syncMeters();
	}

	/** The series follow the config: one set per feed and per list it names now. */
	private void syncMeters() {
		FeederConfig cfg = config;
		synchronized (meters) {
			if (meters.isEmpty())
				return;
			try {
				for (Map.Entry<Object, Object> entry : meters.entrySet())
					entry.setValue(FeederMeters.sync(entry.getValue(), entry.getKey(), this,
							cfg.feeds().stream().map(FeederConfig.Feed::name).toList(), cfg.lists()));
			} catch (LinkageError | RuntimeException e) {
				// a node whose registry is not the Micrometer this was built with: status still has every number
				if (!metersFailed)
					LOG.warn("reputation-feeder: no metrics are exported: {}", String.valueOf(e));
				metersFailed = true;
			}
		}
	}

	private FeedState stateOf(String feed) {
		return states.get(feed);
	}

	double feedEntries(String feed) {
		FeedState state = stateOf(feed);
		List<Block> good = (null == state) ? null : state.good;
		return (null == good) ? 0 : good.size();
	}

	/** Seconds since the publisher last gave or confirmed what the feed holds; NaN with nothing held. */
	double feedAgeSeconds(String feed) {
		FeedState state = stateOf(feed);
		Instant success = (null == state || null == state.good) ? null : state.lastSuccess;
		return (null == success) ? Double.NaN : Math.max(0, Duration.between(success, clock.instant()).toMillis() / 1000.0);
	}

	double feedExpired(String feed) {
		FeedState state = stateOf(feed);
		return (null != state && state.expired) ? 1 : 0;
	}

	/** @param outcome ok, unchanged, refused or failed */
	double feedFetches(String feed, String outcome) {
		FeedState state = stateOf(feed);
		if (null == state)
			return 0;
		return switch (outcome) {
			case "ok" -> state.fetched.get();
			case "unchanged" -> state.unchanged.get();
			case "refused" -> state.refused.get();
			default -> state.failed.get();
		};
	}

	double listBlocks(String list) {
		synchronized (lists) {
			ListState ls = listStates.get(list);
			return (null == ls) ? 0 : Math.max(0, ls.blocks);
		}
	}

	double listProtected(String list) {
		synchronized (lists) {
			ListState ls = listStates.get(list);
			return (null == ls) ? 0 : ls.protectedBlocks;
		}
	}

	private void cancel() {
		for (ScheduledFuture<?> task : scheduled.values())
			task.cancel(false);
		scheduled.clear();
		if (null != sweep)
			sweep.cancel(false);
		sweep = null;
	}

	private static void forget(FeedState state) {
		state.good = null;
		state.notices = List.of();
		state.labels = Map.of();
		state.resource = null;
		state.shape = null;
		state.token = null;
		state.etag = null;
		state.lastModified = null;
		state.lastSuccess = null;
		state.lastChanged = null;
		state.expired = false;
	}

	/**
	 * When the feed is next fetched: at once with nothing held, else {@code every} after its last success - and never
	 * within the publisher's {@code gap} of the last attempt at the same URL, restarts and reloads included.
	 */
	private static Duration dueIn(FeederConfig.Feed feed, FeedState state, Instant now) {
		Instant due = (null == state.good) ? now : state.lastSuccess.plus(feed.every());
		Instant notBefore = notBefore(feed, state);
		if (null != notBefore && notBefore.isAfter(due))
			due = notBefore;
		return due.isAfter(now) ? Duration.between(now, due) : Duration.ZERO;
	}

	/** The end of the publisher's gap after the last attempt at this URL; null with no such attempt. */
	private static Instant notBefore(FeederConfig.Feed feed, FeedState state) {
		Instant attempt = state.lastAttempt;
		return (null == attempt || !feed.url().toString().equals(state.url)) ? null : attempt.plus(feed.gap());
	}

	// ---- one fetch -----------------------------------------------------------------------------------------------

	/** Fetches one feed and takes its result - or keeps what the feed held and says why. One run per feed at a time. */
	void run(FeederConfig.Feed feed) {
		FeedState state = states.get(feed.name());
		FeedFetcher f = fetcher;
		if (null == state || null == f || !started || !state.running.tryLock())
			return;
		try {
			Instant now = clock.instant();
			state.lastAttempt = now;
			state.url = feed.url().toString();
			boolean conditional = null != state.good && feed.shape().equals(state.shape);
			FeedFetcher.Fetched got = null;
			String resource = null;
			boolean confirmed;
			if (feed.discover())
			{
				// the publisher's page names the file, whose address changes with every publication. The same file
				// again is the publisher confirming what is held - and is not downloaded
				URI file = Formats.azureFile(f.fetch(route.apply(feed.url()), PAGE_MAX_BYTES, null, null).body());
				resource = file.toString();
				confirmed = conditional && resource.equals(state.resource);
				if (!confirmed)
					got = f.fetch(route.apply(file), feed.format().maxBytes(), null, null);
			}
			else
			{
				got = f.fetch(route.apply(feed.url()), feed.format().maxBytes(), conditional ? state.etag : null,
						conditional ? state.lastModified : null);
				confirmed = got.notModified();
			}
			if (confirmed)
			{
				// the publisher confirms what is held: it is good for another max-age
				state.lastSuccess = now;
				state.unchanged.incrementAndGet();
				if (markExpiry(feed, state, now))
					synchronized (lists) {
						rebuild(feed.list());
					}
			}
			else
			{
				take(feed, state, Formats.parse(feed, got.body()), got, resource, now);
				state.fetched.incrementAndGet();
			}
			state.lastError = null;
			state.consecutiveFailures = 0;
		} catch (Formats.Refused e) {
			state.refused.incrementAndGet();
			failed(feed, state, e.getMessage());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			state.failed.incrementAndGet();
			failed(feed, state, "interrupted");
		} catch (IOException | RuntimeException e) {
			state.failed.incrementAndGet();
			failed(feed, state, why(e));
		} finally {
			saveState();
			state.running.unlock();
			reportHealth();
		}
	}

	/** A result that passed every check becomes the feed's, and its list is written. */
	private void take(FeederConfig.Feed feed, FeedState state, Formats.Parsed parsed, FeedFetcher.Fetched got,
			String resource, Instant now) throws Formats.Refused {
		List<Block> beforeGood = state.good;
		List<String> beforeNotices = state.notices;
		Map<Block, String> beforeLabels = state.labels;
		String beforeResource = state.resource;
		String beforeShape = state.shape;
		String beforeToken = state.token;
		String beforeEtag = state.etag;
		String beforeModified = state.lastModified;
		Instant beforeSuccess = state.lastSuccess;
		Instant beforeChanged = state.lastChanged;
		boolean beforeExpired = state.expired;

		boolean same = parsed.blocks().equals(beforeGood);
		List<String> notices = new ArrayList<>();
		for (String notice : parsed.notices())
			notices.add(plain(notice, 200));
		state.good = List.copyOf(parsed.blocks());
		state.notices = List.copyOf(notices);
		state.labels = Map.copyOf(parsed.labels());
		state.resource = resource;
		state.shape = feed.shape();
		// a discovered file's name is its date: part of the publisher's version of it
		String token = (null == resource) ? parsed.token()
				: ((null == parsed.token()) ? "" : parsed.token() + " ") + Formats.fileName(URI.create(resource));
		state.token = (null == token) ? null : plain(token, 64);
		state.etag = got.etag();
		state.lastModified = got.lastModified();
		state.lastSuccess = now;
		if (!same || null == beforeChanged)
			state.lastChanged = now;
		state.expired = false;
		state.expiredLogged = null;

		String refusal;
		synchronized (lists) {
			refusal = rebuild(feed.list());
			if (null != refusal)
			{
				// the node's own check of the lines disagreed with this plugin's: the list keeps the last result
				state.good = beforeGood;
				state.notices = beforeNotices;
				state.labels = beforeLabels;
				state.resource = beforeResource;
				state.shape = beforeShape;
				state.token = beforeToken;
				state.etag = beforeEtag;
				state.lastModified = beforeModified;
				state.lastSuccess = beforeSuccess;
				state.lastChanged = beforeChanged;
				state.expired = beforeExpired;
				rebuild(feed.list());
			}
		}
		if (null != refusal)
			throw new Formats.Refused("the node refused the list with this result: " + refusal);
		saveGood(feed, state);
		if (!same)
			LOG.info("reputation-feeder: {} now holds {} address blocks from {} - on lists/{}.txt", feed.name(),
					parsed.blocks().size(), feed.url(), feed.list());
	}

	/** Whether a fetch of the feed is under way - for the tests. */
	boolean isRunning(String feed) {
		FeedState state = states.get(feed);
		return null != state && state.running.isLocked();
	}

	private static void failed(FeederConfig.Feed feed, FeedState state, String why) {
		state.lastError = why;
		state.consecutiveFailures++;
		LOG.warn("reputation-feeder: {} not refreshed from {} - it keeps what it held: {}", feed.name(), feed.url(), why);
	}

	private static String why(Exception e) {
		return (null == e.getMessage()) ? e.getClass().getSimpleName() : e.getMessage();
	}

	// ---- expiry ----------------------------------------------------------------------------------------------------

	/**
	 * Sets whether what the feed holds is past its {@code max-age}.
	 *
	 * @return whether that changed - its list is then written again
	 */
	private boolean markExpiry(FeederConfig.Feed feed, FeedState state, Instant now) {
		boolean expired = null != state.good && null != state.lastSuccess
				&& !state.lastSuccess.plus(feed.maxAge()).isAfter(now);
		if (!expired)
			state.expiredLogged = null;
		else if (null == state.expiredLogged || !state.expiredLogged.plus(RELOG).isAfter(now))
		{
			state.expiredLogged = now;
			LOG.error("reputation-feeder: {} was last confirmed by {} at {} - older than max-age {}, so its {} address"
					+ " blocks are OFF lists/{}.txt until a fetch succeeds (last error: {}); logged again every {} minutes",
					feed.name(), feed.url(), state.lastSuccess, FeederConfig.text(feed.maxAge()), state.good.size(),
					feed.list(), state.lastError, RELOG.toMinutes());
		}
		boolean changed = expired != state.expired;
		state.expired = expired;
		return changed;
	}

	/** Every minute: feeds that ran out leave their lists, and a list that could not be written is tried again. */
	void sweep() {
		FeederConfig cfg = config;
		Instant now = clock.instant();
		Set<String> dirty = new HashSet<>();
		for (FeederConfig.Feed feed : cfg.feeds())
		{
			FeedState state = states.get(feed.name());
			if (null != state && markExpiry(feed, state, now))
				dirty.add(feed.list());
		}
		synchronized (lists) {
			for (String list : cfg.lists())
			{
				ListState ls = listStates.get(list);
				if (dirty.contains(list) || (null != ls && null != ls.writeError))
					rebuild(list);
			}
		}
		reportHealth();
	}

	// ---- health ----------------------------------------------------------------------------------------------------

	/**
	 * What stops the plugin doing its job, as the node is told: the feeds past their {@code max-age}, whose blocks are
	 * off their lists. Null with none. Nothing in it changes with the clock alone, so a standing trouble is one report.
	 *
	 * <p>Only expiry: a feed that fails and still holds a result within its {@code max-age} is doing its job, and a
	 * list an operator's file stands in the way of is the node's own finding - it reports that itself.
	 */
	String healthReason() {
		FeederConfig cfg = config;
		List<String> expired = new ArrayList<>();
		String error = null;
		for (FeederConfig.Feed feed : cfg.feeds())
		{
			FeedState state = states.get(feed.name());
			Instant success = (null == state) ? null : state.lastSuccess;
			if (null == state || !state.expired || null == success)
				continue;
			error = state.lastError;
			expired.add(feed.name() + " (lists/" + feed.list() + ".txt, last confirmed " + success.truncatedTo(ChronoUnit.SECONDS)
					+ ", max-age " + FeederConfig.text(feed.maxAge()) + ")");
		}
		if (expired.isEmpty())
			return null;
		if (1 == expired.size())
			return "1 feed is expired - its address blocks are off the list until a fetch succeeds: " + expired.get(0)
					+ ((null == error) ? "" : " - last error: " + plain(error, 160));
		int more = expired.size() - HEALTH_FEEDS;
		return expired.size() + " feeds are expired - their address blocks are off the lists until a fetch succeeds: "
				+ String.join("; ", expired.subList(0, Math.min(expired.size(), HEALTH_FEEDS)))
				+ ((0 < more) ? "; and " + more + " more (reputation-feeder-status has each)" : "");
	}

	/** Tells the node when what {@link #healthReason()} says has changed since it was last told in this start. */
	private void reportHealth() {
		PluginContext c = context;
		synchronized (health) {
			if (!started || null == c)
				return;
			String reason = healthReason();
			if (healthSaid && java.util.Objects.equals(reason, healthReason))
				return;
			healthSaid = true;
			healthReason = reason;
			if (!nodeHealth.report(c, reason) && null != reason && !nodeHealth.offered() && !healthUnheard)
			{
				healthUnheard = true;
				LOG.info("reputation-feeder: this node has no PluginContext.reportHealth (before 2.16.0) - an expired feed"
						+ " does not show as a degraded plugin; watch frontcache_reputation_feed_expired or this log");
			}
		}
	}

	// ---- the lists ---------------------------------------------------------------------------------------------------

	/**
	 * Writes one list from what its feeds hold now - when that differs from what was last written. Call holding
	 * {@link #lists}.
	 *
	 * @return null, or why the node refused the lines as not being addresses (any other failure - an operator's file,
	 *         a disk - is the list's {@code writeError} and is tried again by the sweep)
	 */
	private String rebuild(String list) {
		PluginContext c = context;
		FeederConfig cfg = config;
		if (!started || null == c)
			return null;
		ListState ls = listStates.computeIfAbsent(list, l -> new ListState());
		List<FeederConfig.Feed> feeds = cfg.feedsOf(list);

		// what each feed contributes: its last good result, unless it ran out, less what the operator vouches for
		Map<String, List<Block>> parts = new HashMap<>();
		List<Block> all = new ArrayList<>();
		int protectedBlocks = 0;
		for (FeederConfig.Feed feed : feeds)
		{
			FeedState state = states.get(feed.name());
			List<Block> good = (null == state) ? null : state.good;
			if (null == good || state.expired)
				continue;
			List<Block> part = new ArrayList<>(good.size());
			for (Block block : good)
			{
				if (cfg.never().isEmpty() || !block.overlapsAny(cfg.never()))
					part.add(block);
				else
				{
					// exactly the vouched-for addresses are cut out: the rest of the block stays on the list
					protectedBlocks++;
					part.addAll(block.minusAll(cfg.never()));
				}
			}
			parts.put(feed.name(), part);
			all.addAll(part);
		}
		Set<Block> keep = Block.collapse(all);

		List<String> lines = new ArrayList<>(all.size() + 8 * feeds.size());
		int covered = 0;
		for (FeederConfig.Feed feed : feeds)
		{
			FeedState state = states.get(feed.name());
			String where = feed.name() + ": " + plain(feed.url().toString(), 300);
			List<Block> part = parts.get(feed.name());
			if (null == part)
			{
				lines.add((null == state || null == state.good) ? "# " + where + " - nothing fetched yet"
						: "# " + where + " - EXPIRED: last confirmed " + state.lastSuccess.truncatedTo(ChronoUnit.SECONDS)
								+ ", older than max-age " + FeederConfig.text(feed.maxAge()) + " - its blocks are off the list");
				continue;
			}
			List<String> entries = new ArrayList<>(part.size());
			for (Block block : part)
			{
				if (keep.remove(block))   // once: an equal block of a later feed is covered
					entries.add(block.text());
				else
					covered++;
			}
			lines.add("# " + where);
			for (String notice : state.notices)
				lines.add("# " + notice);
			lines.add("# " + entries.size() + " address blocks - changed " + state.lastChanged.truncatedTo(ChronoUnit.SECONDS)
					+ ((null == state.token) ? "" : " (" + state.token + ")"));
			lines.addAll(entries);
		}

		String content = String.join("\n", lines);
		if (content.equals(ls.written))
			return null;
		ls.covered = covered;
		ls.protectedBlocks = protectedBlocks;
		if (lines.size() + 1 > MAX_LIST_LINES)
		{
			// never truncated: which part of a source to leave out is not a plugin's decision
			writeFailed(list, ls, "the list would hold " + (lines.size() + 1) + " lines - a list holds at most "
					+ MAX_LIST_LINES + "; it keeps what it had (narrow a feed, or split the list)");
			return null;
		}
		try {
			ls.blocks = c.writeList(list, lines);
			ls.written = content;
			ls.writeError = null;
			known.add(list);
			return null;
		} catch (IllegalArgumentException e) {
			writeFailed(list, ls, why(e));
			return why(e);
		} catch (IOException | RuntimeException e) {
			// an operator's file (never overwritten), a full disk, a node without writeList
			writeFailed(list, ls, why(e));
			return null;
		}
	}

	private static void writeFailed(String list, ListState ls, String why) {
		if (!why.equals(ls.writeError))
			LOG.warn("reputation-feeder: lists/{}.txt keeps what it had: {}", list, why);
		ls.writeError = why;
	}

	/**
	 * Empties a list of the plugin's - never an operator's file, and never creating one. Call holding {@link #lists}.
	 */
	private void empty(PluginContext c, String list, String why) {
		ListState ls = listStates.get(list);
		if (null != ls)
			ls.written = null;
		if (!isMine(c, list))
			return;
		try {
			c.writeList(list, List.of("# " + why));
			if (null != ls)
				ls.blocks = 0;
		} catch (IOException | RuntimeException e) {
			LOG.warn("reputation-feeder: lists/{}.txt could not be emptied ({}): {} - delete the file if the plugin is"
					+ " being removed", list, why, why(e));
		}
	}

	/** Whether the list's file exists and starts with this plugin's marker. */
	private static boolean isMine(PluginContext c, String list) {
		File home = c.frontcacheHome();
		File file = (null == home) ? null : new File(home, "conf/lists/" + list + ".txt");
		if (null == file || !file.isFile())
			return false;
		try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
			for (String line = reader.readLine(); null != line; line = reader.readLine())
				if (!line.isBlank())
					return ("# managed by plugin " + c.manifest().id()).equals(line.strip());
			return false;
		} catch (IOException e) {
			return false;
		}
	}

	/** One line of printable ASCII, for a comment: nothing fetched reaches a list as anything but an address or this. */
	static String plain(String text, int max) {
		StringBuilder out = new StringBuilder();
		for (int i = 0; i < text.length() && out.length() < max; i++)
		{
			char c = text.charAt(i);
			out.append((c >= 0x20 && c <= 0x7e) ? c : '?');
		}
		return out.toString().strip();
	}

	// ---- the files in plugins/reputation-feeder/data/: state.properties, <feed>.feed ---------------------------------

	private File dataFile(String name) {
		PluginContext c = context;
		File dir = (null == c) ? null : c.dataDirectory();
		return (null == dir) ? null : new File(dir, name);
	}

	/** At start: what each feed held, when it was last attempted and confirmed, and the lists written. */
	private void loadState() {
		Properties p = new Properties();
		File file = dataFile("state.properties");
		if (null != file && file.isFile())
		{
			try (InputStream in = Files.newInputStream(file.toPath())) {
				p.load(in);
			} catch (IOException | RuntimeException e) {
				LOG.warn("reputation-feeder: cannot read {} - every feed is fetched afresh", file);
				p.clear();
			}
		}
		synchronized (lists) {
			for (String list : p.getProperty("lists", "").split(","))
				if (FeederConfig.NAME.matcher(list).matches())
					known.add(list);
		}
		for (FeederConfig.Feed feed : config.feeds())
		{
			String name = feed.name();
			if (states.containsKey(name))
				continue;   // a reload: what the running plugin holds is newer than the file
			FeedState state = new FeedState();
			states.put(name, state);
			try {
				state.url = p.getProperty(name + ".url");
				state.lastAttempt = instant(p.getProperty(name + ".attempt"));
				if (!feed.shape().equals(p.getProperty(name + ".shape")) || null == p.getProperty(name + ".success"))
					continue;
				List<String> notices = new ArrayList<>();
				Map<Block, String> labels = new HashMap<>();
				List<Block> blocks = readGood(feed, notices, labels);
				if (null == blocks)
					continue;
				state.good = blocks;
				state.notices = List.copyOf(notices);
				state.labels = Map.copyOf(labels);
				state.resource = p.getProperty(name + ".resource");
				state.shape = feed.shape();
				state.lastSuccess = instant(p.getProperty(name + ".success"));
				state.lastChanged = instant(p.getProperty(name + ".changed", p.getProperty(name + ".success")));
				state.token = p.getProperty(name + ".token");
				state.etag = p.getProperty(name + ".etag");
				state.lastModified = p.getProperty(name + ".modified");
			} catch (RuntimeException e) {
				forget(state);   // a file this version did not write
			}
		}
	}

	private static Instant instant(String text) {
		return (null == text) ? null : Instant.parse(text);
	}

	/** The result kept for the feed - judged again, by the bounds the config has now; null with none to use. */
	private List<Block> readGood(FeederConfig.Feed feed, List<String> notices, Map<Block, String> labels) {
		File file = dataFile(feed.name() + ".feed");
		if (null == file || !file.isFile())
			return null;
		try {
			List<Block> blocks = new ArrayList<>();
			for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8))
			{
				if (line.startsWith("# "))
					notices.add(plain(line.substring(2), 200));
				else if (!line.isBlank())
				{
					int tab = line.indexOf('\t');   // <block>, or <block> TAB <label>
					Block block = Block.parse((0 > tab) ? line : line.substring(0, tab));
					if (null == block)
						throw new Formats.Refused("a line that is not an address block");
					blocks.add(block);
					if (-1 < tab && !line.substring(tab + 1).isBlank())
						labels.put(block, plain(line.substring(tab + 1), 80));
				}
			}
			Formats.check(blocks, feed);
			return List.copyOf(blocks);
		} catch (IOException e) {
			LOG.warn("reputation-feeder: what {} held is not used ({}) - it is fetched afresh", feed.name(), why(e));
			return null;
		}
	}

	private void saveGood(FeederConfig.Feed feed, FeedState state) {
		StringBuilder text = new StringBuilder();
		for (String notice : state.notices)
			text.append("# ").append(notice).append('\n');
		Map<Block, String> labels = state.labels;
		for (Block block : state.good)
		{
			String label = labels.get(block);
			text.append(block.text()).append((null == label) ? "" : "\t" + label).append('\n');
		}
		write(dataFile(feed.name() + ".feed"), text.toString(), "a restart fetches " + feed.name() + " again");
	}

	private void saveState() {
		Properties p = new Properties();
		states.forEach((name, state) -> {
			put(p, name + ".url", state.url);
			put(p, name + ".attempt", state.lastAttempt);
			if (null == state.good)
				return;
			put(p, name + ".shape", state.shape);
			put(p, name + ".success", state.lastSuccess);
			put(p, name + ".changed", state.lastChanged);
			put(p, name + ".token", state.token);
			put(p, name + ".resource", state.resource);
			put(p, name + ".etag", state.etag);
			put(p, name + ".modified", state.lastModified);
		});
		synchronized (lists) {
			p.setProperty("lists", String.join(",", known));
		}
		java.io.StringWriter text = new java.io.StringWriter();
		try {
			p.store(text, "reputation-feeder: each feed's last attempt and last good result, and the lists written");
		} catch (IOException e) {
			throw new IllegalStateException(e);   // a StringWriter does not throw
		}
		write(dataFile("state.properties"), text.toString(), "a restart fetches every feed again");
	}

	private static void put(Properties p, String key, Object value) {
		if (null != value)
			p.setProperty(key, value.toString());
	}

	private void write(File file, String content, String otherwise) {
		if (null == file)
			return;
		synchronized (files) {
			try {
				Files.createDirectories(file.getParentFile().toPath());
				Path temp = Files.createTempFile(file.getParentFile().toPath(), ".reputation-feeder", ".tmp");
				try {
					Files.writeString(temp, content, StandardCharsets.UTF_8);
					try {
						Files.move(temp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
					} catch (AtomicMoveNotSupportedException e) {
						Files.move(temp, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
					}
				} finally {
					Files.deleteIfExists(temp);
				}
			} catch (IOException e) {
				LOG.warn("reputation-feeder: cannot write {} - {}", file, otherwise);
			}
		}
	}

	private void delete(File file) {
		if (null == file)
			return;
		synchronized (files) {
			try {
				Files.deleteIfExists(file.toPath());
			} catch (IOException e) {
				LOG.warn("reputation-feeder: cannot delete {}", file);
			}
		}
	}

	// ---- management ----------------------------------------------------------------------------------------------

	@Override
	public Map<String, ManagementAction> managementActions() {
		return Map.of(STATUS, new ManagementAction() {
			@Override
			public String description() {
				return "each reputation feed (last fetch, address blocks, valid until, errors, next run) and each list it keeps";
			}

			@Override
			public ActionResponse handle(ManagementRequest request) {
				return status(STATUS);
			}
		}, REFRESH, new ManagementAction() {
			@Override
			public String description() {
				return "fetch every reputation feed now, or the one named by feed=<name> - not sooner after its last"
						+ " attempt than its publisher allows (write-gated)";
			}

			@Override
			public ActionResponse handle(ManagementRequest request) {
				return refresh(request);
			}
		}, LOOKUP, new ManagementAction() {
			@Override
			public String description() {
				return "which feeds and lists hold address=<ip>, through which block, and what the source says of it";
			}

			@Override
			public ActionResponse handle(ManagementRequest request) {
				return lookup(request);
			}
		});
	}

	/**
	 * "Why was this customer challenged?" - reads only, and keeps nothing: the lists are published data, and the
	 * address is the operator's to ask about.
	 */
	private ActionResponse lookup(ManagementRequest request) {
		Block address = Block.parse(request.parameter("address"));
		if (null == address || address.prefix() != (address.isV6() ? 128 : 32))
			return error(LOOKUP, "address=<ip> is required - one IPv4 or IPv6 address, not a block or a name");
		FeederConfig cfg = config;
		FeederLookupResponse response = new FeederLookupResponse();
		response.setAction(LOOKUP);
		response.setResponseStatus(ActionResponse.RESPONSE_STATUS_OK);
		response.setAddress(address.text());
		boolean vouched = address.overlapsAny(cfg.never());
		for (FeederConfig.Feed feed : cfg.feeds())
		{
			FeedState state = states.get(feed.name());
			List<Block> good = (null == state) ? null : state.good;
			if (null == good)
				continue;
			String listError;
			synchronized (lists) {
				ListState ls = listStates.get(feed.list());
				listError = (null == ls || null == ls.written) ? ((null == ls || null == ls.writeError)
						? "it is not written yet" : ls.writeError) : ls.writeError;
			}
			String note = !started ? "the plugin is not running - its lists are empty"
					: state.expired ? "the feed is expired - its blocks are off the list"
					: vouched ? "the address is in never - cut out of the list"
					: (null != listError) ? "the list keeps what it had: " + listError : null;
			Map<Block, String> labels = state.labels;
			int found = 0;
			for (Block block : good)
			{
				if (!block.contains(address))
					continue;
				response.getHits().add(new FeederLookupResponse.Hit(feed.name(), feed.source(),
						"lists/" + feed.list() + ".txt", block.text(), labels.get(block), null == note, note));
				if (++found >= LOOKUP_BLOCKS)
					break;
			}
		}
		return response;
	}

	private ActionResponse refresh(ManagementRequest request) {
		if (!request.isAuthorizedToWrite())
			return error(REFRESH, "reputation-feeder-refresh rewrites conf/lists - it needs the write gate");
		String only = request.parameter("feed");
		ScheduledExecutorService s;
		synchronized (this) {
			s = scheduler;
		}
		if (null == s || !started)
			return error(REFRESH, "reputation-feeder is not running");
		FeederConfig cfg = config;
		Instant now = clock.instant();
		List<String> notes = new ArrayList<>();
		boolean any = false;
		boolean named = false;
		for (FeederConfig.Feed feed : cfg.feeds())
		{
			if (null != only && !only.equals(feed.name()))
				continue;
			named = true;
			FeedState state = states.get(feed.name());
			Instant notBefore = (null == state) ? null : notBefore(feed, state);
			if (null != notBefore && notBefore.isAfter(now))
			{
				// the publisher's limit holds on every path: a refresh in a loop must not get the node firewalled
				notes.add(feed.name() + " was last attempted " + state.lastAttempt.truncatedTo(ChronoUnit.SECONDS)
						+ " - not fetched again before " + notBefore.truncatedTo(ChronoUnit.SECONDS));
				continue;
			}
			s.execute(() -> run(feed));
			any = true;
		}
		if (!named)
			return error(REFRESH, (null == only) ? "no feed is configured" : "no feed is named '" + only + "'");
		if (!any)
			return error(REFRESH, String.join("; ", notes));
		FeederStatusResponse response = status(REFRESH);
		response.getNotes().addAll(notes);
		return response;
	}

	FeederStatusResponse status(String action) {
		FeederConfig cfg = config;
		Instant now = clock.instant();
		FeederStatusResponse response = new FeederStatusResponse();
		response.setAction(action);
		response.setResponseStatus(ActionResponse.RESPONSE_STATUS_OK);
		response.setHealth(started ? healthReason() : null);
		response.setHealthReported(nodeHealth.offered());
		for (FeederConfig.Feed feed : cfg.feeds())
		{
			FeedState state = states.get(feed.name());
			if (null == state)
				state = new FeedState();
			List<Block> good = state.good;
			Instant success = state.lastSuccess;
			Instant notBefore = notBefore(feed, state);
			ScheduledFuture<?> next;
			synchronized (this) {
				next = scheduled.get(feed.name());
			}
			response.getFeeds().add(new FeederStatusResponse.FeedStatus(feed.name(), feed.source(), feed.url().toString(),
					feed.format().key(), "lists/" + feed.list() + ".txt", FeederConfig.text(feed.every()),
					FeederConfig.text(feed.maxAge()), iso(state.lastAttempt), iso(success), iso(state.lastChanged),
					(null == good) ? -1 : good.size(), state.token,
					(null == good || null == success) ? null : iso(success.plus(feed.maxAge())), state.expired,
					state.lastError, state.consecutiveFailures,
					(null != notBefore && notBefore.isAfter(now)) ? iso(notBefore) : null,
					(null != next && !next.isDone()) ? Math.max(0, next.getDelay(TimeUnit.SECONDS)) : -1,
					state.fetched.get(), state.unchanged.get(), state.refused.get(), state.failed.get()));
		}
		synchronized (lists) {
			for (String list : cfg.lists())
			{
				ListState ls = listStates.getOrDefault(list, new ListState());
				response.getLists().add(new FeederStatusResponse.ListStatus(list, "lists/" + list + ".txt",
						cfg.feedsOf(list).stream().map(FeederConfig.Feed::name).toList(), ls.blocks, ls.covered,
						ls.protectedBlocks, ls.writeError));
			}
		}
		return response;
	}

	private static ActionResponse error(String action, String why) {
		ActionResponse response = new FeederStatusResponse();
		response.setAction(action);
		response.setResponseStatus(ActionResponse.RESPONSE_STATUS_ERROR);
		response.setErrorDescription(why);
		return response;
	}

	private static String iso(Instant instant) {
		return (null == instant) ? null : instant.truncatedTo(ChronoUnit.MILLIS).toString();
	}
}
