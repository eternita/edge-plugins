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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;

import org.frontcache.io.ActionResponse;
import org.frontcache.plugin.FrontcachePlugin;
import org.frontcache.plugin.PluginConfigException;
import org.frontcache.plugin.testkit.FakeManagementRequest;
import org.frontcache.plugin.testkit.PluginContract;
import org.frontcache.plugin.testkit.PluginHarness;
import org.frontcache.plugin.testkit.TestPluginContext;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.sun.net.httpserver.HttpServer;

/**
 * The feeder against a loopback HTTP server standing in for the publishers - no network in the tests: every URL that
 * is not the server's own (a preset's included) is routed to it, as {@code /routed/<host><path>}. Time is a clock the
 * tests move.
 */
public class ReputationFeederPluginTest extends PluginContract {

	private static final String MARKER = "# managed by plugin reputation-feeder";

	/** What the publisher answers for a path: a status, a body, and an ETag (null: none). */
	private record Answer(int status, String body, String etag) {
		static Answer ok(String body) {
			return new Answer(200, body, null);
		}
	}

	static final class MovableClock extends Clock {
		private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-15T10:00:00Z"));

		void advance(Duration by) {
			now.updateAndGet(t -> t.plus(by));
		}

		@Override
		public Instant instant() {
			return now.get();
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}
	}

	private HttpServer server;
	private volatile String base;
	private final Map<String, Answer> answers = new ConcurrentHashMap<>();
	private final Map<String, String> ifNoneMatch = new ConcurrentHashMap<>();
	private final AtomicInteger hits = new AtomicInteger();
	private volatile String userAgent;
	private final MovableClock clock = new MovableClock();
	private final UnaryOperator<URI> route = url -> "127.0.0.1".equals(url.getHost()) ? url
			: URI.create(base + "/routed/" + url.getHost() + url.getPath());
	private String lastConfig;

	/** What the plugin told the node of its health, in order - null for "nothing is wrong (any more)". */
	private final List<String> told = Collections.synchronizedList(new ArrayList<>());
	private final NodeHealth nodeHealth = new NodeHealth() {
		@Override
		synchronized boolean report(Object context, String reason) {
			told.add(reason);
			return super.report(context, reason);   // the testkit's context, where it has reportHealth (2.16.0)
		}
	};

	@Before
	public void startPublisher() throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", exchange -> {
			hits.incrementAndGet();
			String path = exchange.getRequestURI().getPath();
			userAgent = exchange.getRequestHeaders().getFirst("User-Agent");
			String sent = exchange.getRequestHeaders().getFirst("If-None-Match");
			ifNoneMatch.put(path, (null == sent) ? "" : sent);
			Answer answer = answers.getOrDefault(path, new Answer(404, "", null));
			if (200 == answer.status() && null != answer.etag())
			{
				if (answer.etag().equals(sent))
				{
					exchange.sendResponseHeaders(304, -1);
					exchange.close();
					return;
				}
				exchange.getResponseHeaders().add("ETag", answer.etag());
			}
			byte[] body = answer.body().getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(answer.status(), body.length == 0 ? -1 : body.length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(body);
			}
		});
		server.start();
		base = "http://127.0.0.1:" + server.getAddress().getPort();
	}

	@After
	public void stopPublisher() {
		server.stop(0);
	}

	// ---- the contract ------------------------------------------------------------------------------------------------

	@Override
	protected Class<? extends FrontcachePlugin> pluginClass() {
		return ReputationFeederPlugin.class;
	}

	/** The node constructs the plugin with the real clock, the publishers and a spread; here all three are the test's. */
	@Override
	protected PluginHarness newHarness() {
		return PluginHarness.of(new ReputationFeederPlugin(clock, route, () -> 0.0, nodeHealth),
				PluginHarness.manifestOf(ReputationFeederPlugin.class));
	}

	@Override
	protected List<String> acceptedConfigs() {
		// applied to the running plugin, which fetches at once - from the test's server, which answers 404
		return List.of("", "feeds = []",
				"feeds = [\n { source = tor-exits }\n { source = spamhaus-drop }\n { source = spamhaus-drop-v6, list = spamhaus-drop }\n"
						+ " { source = aws, list = datacenter }\n { source = gcp, list = datacenter }\n"
						+ " { source = azure, list = datacenter }\n]\n"
						+ "never = [\"203.0.113.0/24\", \"2001:db8:40::/48\"]\ntimeout = 2s",
				"feeds = [ { source = azure, name = azure-eu, tags = [AzureCloud.westeurope, AzureCloud.northeurope], except-tags = [] } ]",
				"feeds = [ { name = az, url = \"https://mirror.example/ServiceTags_Public.json\", format = azure } ]",
				"feeds = [ { name = a.b_c-1, url = \"http://localhost:9/a\", format = text, every = 1m, max-age = 2m } ]",
				"feeds = [ { source = aws, name = aws-eu, regions = [eu-west-1, eu-central-1], services = [EC2, S3],"
						+ " except-services = [], every = 1h, max-age = 2h, min-entries = 1, max-entries = 100 } ]",
				"feeds = [ { source = gcp, scopes = us-east1 }, { source = gcp, name = gcp-eu, scopes = [europe-west1] } ]",
				"feeds = [ { source = spamhaus-drop, url = \"https://mirror.example/drop.json\", every = 1h } ]",
				"feeds = [ { name = t, url = \"https://feeds.example/t.txt\", format = text, every = 30d, max-age = 365d } ]",
				"never = 198.51.100.7\ntimeout = 5m");
	}

	@Override
	protected List<String> refusedConfigs() {
		return List.of(
				"feed = []",
				"feeds = \"tor-exits\"",
				"feeds = [ \"tor-exits\" ]",
				"feeds = [ { source = tor } ]",
				"feeds = [ { source = tor-exits, format = text } ]",
				"feeds = [ { source = tor-exits }, { source = tor-exits } ]",
				"feeds = [ { source = tor-exits, sorce = x } ]",
				"feeds = [ { name = a } ]",
				"feeds = [ { name = a, url = \"https://feeds.example/a\" } ]",
				"feeds = [ { name = a, format = text } ]",
				"feeds = [ { url = \"https://feeds.example/a\", format = text } ]",
				"feeds = [ { name = a, url = \"https://feeds.example/a\", format = csv } ]",
				"feeds = [ { name = A, url = \"https://feeds.example/a\", format = text } ]",
				"feeds = [ { name = \"../x\", url = \"https://feeds.example/a\", format = text } ]",
				"feeds = [ { name = a, list = \"../x\", url = \"https://feeds.example/a\", format = text } ]",
				"feeds = [ { name = a, url = \"http://feeds.example/a\", format = text } ]",
				"feeds = [ { name = a, url = \"ftp://127.0.0.1/a\", format = text } ]",
				"feeds = [ { name = a, url = \"https://user:pw@feeds.example/a\", format = text } ]",
				"feeds = [ { name = a, url = \"not a url\", format = text } ]",
				// the publishers' floors
				"feeds = [ { source = spamhaus-drop, every = 1h } ]",
				"feeds = [ { source = spamhaus-drop-v6, every = 23h } ]",
				"feeds = [ { source = tor-exits, every = 10m } ]",
				"feeds = [ { source = aws, every = 30m } ]",
				"feeds = [ { name = a, url = \"https://feeds.example/a\", format = text, every = 10s } ]",
				"feeds = [ { name = a, url = \"https://feeds.example/a\", format = text, every = 31d } ]",
				"feeds = [ { name = a, url = \"https://feeds.example/a\", format = text, every = soon } ]",
				// a feed must outlive a missed fetch
				"feeds = [ { name = a, url = \"https://feeds.example/a\", format = text, every = 1h, max-age = 1h } ]",
				"feeds = [ { source = tor-exits, max-age = 366d } ]",
				"feeds = [ { source = tor-exits, min-entries = 0 } ]",
				"feeds = [ { source = tor-exits, max-entries = 50001 } ]",
				"feeds = [ { source = tor-exits, min-entries = 20000 } ]",
				"feeds = [ { source = tor-exits, max-entries = many } ]",
				// filters belong to their format
				"feeds = [ { source = tor-exits, services = [EC2] } ]",
				"feeds = [ { source = gcp, regions = [us-east-1] } ]",
				"feeds = [ { source = aws, scopes = [us-east1] } ]",
				"feeds = [ { source = aws, tags = [AzureCloud] } ]",
				"feeds = [ { source = azure, services = [EC2] } ]",
				"feeds = [ { source = azure, tags = [] } ]",
				"feeds = [ { source = azure, tags = [AzureTrafficManager] } ]",
				"feeds = [ { source = azure, every = 30m } ]",
				"feeds = [ { source = aws, services = [] } ]",
				"feeds = [ { source = aws, services = [CLOUDFRONT] } ]",
				"feeds = [ { source = aws, services = [EC2], except-services = [EC2] } ]",
				"feeds = [ { source = aws, services = [\"EC2 or 1=1\"] } ]",
				"feeds = [ { source = aws, regions = [ 42, { a = b } ] } ]",
				"never = [\"office.example.com\"]",
				"never = [\"198.51.100.0/33\"]",
				"never = { a = b }",
				"timeout = 0s",
				"timeout = 10m",
				nine("list"));
	}

	/** Nine feeds, each with a list of its own - one more than a config may keep. */
	private static String nine(String prefix) {
		StringBuilder feeds = new StringBuilder("feeds = [");
		for (int i = 1; i <= 9; i++)
			feeds.append("\n { name = f").append(i).append(", list = ").append(prefix).append(i)
					.append(", url = \"https://feeds.example/").append(i).append("\", format = text }");
		return feeds.append("\n]").toString();
	}

	// ---- helpers -------------------------------------------------------------------------------------------------------

	private ReputationFeederPlugin plugin() {
		return (ReputationFeederPlugin) harness.plugin();
	}

	/** One feed of the test's server: {@code { name, list, url, format, every = 1h <more> }}. */
	private String feed(String name, String list, String path, String format, String more) {
		return "{ name = " + name + ", list = " + list + ", url = \"" + base + path + "\", format = " + format + ", every = 1h"
				+ more + " }";
	}

	private void configure(String... feedsThenMore) throws PluginConfigException {
		StringBuilder hocon = new StringBuilder("timeout = 2s\nfeeds = [");
		String more = "";
		for (String part : feedsThenMore)
		{
			if (part.startsWith("{"))
				hocon.append("\n ").append(part);   // a newline between two objects: side by side on one line they are MERGED
			else
				more = part;
		}
		lastConfig = hocon.append("\n]\n").append(more).toString();
		harness.configure(lastConfig);
	}

	private FeederStatusResponse status() {
		try {
			return (FeederStatusResponse) harness.call(ReputationFeederPlugin.STATUS);
		} catch (IOException e) {
			throw new AssertionError(e);
		}
	}

	private List<String> list(String name) {
		try {
			return harness.context().readList(name);
		} catch (IOException e) {
			throw new AssertionError(e);
		}
	}

	private void await(String what, BooleanSupplier condition) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 15_000;
		while (!condition.getAsBoolean())
		{
			if (System.currentTimeMillis() > deadline)
				fail("timed out waiting for " + what + " - feeds " + status().getFeeds() + ", lists " + status().getLists());
			Thread.sleep(20);
		}
	}

	/** Whether each feed was attempted and is not being fetched now. */
	private boolean settled(String... feeds) {
		FeederStatusResponse status = status();
		for (String feed : feeds)
			if (null == status.feed(feed) || null == status.feed(feed).lastAttempt() || plugin().isRunning(feed))
				return false;
		return true;
	}

	private void awaitSettled(String... feeds) throws InterruptedException {
		await("an attempt of " + String.join(", ", feeds), () -> settled(feeds));
	}

	private ActionResponse refresh(String feed) throws IOException {
		FakeManagementRequest request = FakeManagementRequest.of(ReputationFeederPlugin.REFRESH).writeAuthorized(true);
		return harness.call((null == feed) ? request : request.parameter("feed", feed));
	}

	/** Past the gap between two attempts, then a refresh, waited for. */
	private void refreshAndWait(String feed) throws Exception {
		clock.advance(Duration.ofMinutes(2));
		String before = status().feed(feed).lastAttempt();
		ActionResponse response = refresh(feed);
		assertEquals(response.getErrorDescription(), ActionResponse.RESPONSE_STATUS_OK, response.getResponseStatus());
		await("a new attempt of " + feed, () -> !before.equals(status().feed(feed).lastAttempt()) && !plugin().isRunning(feed));
	}

	// ---- the lists -----------------------------------------------------------------------------------------------------

	@Test
	public void aListIsTheUnionOfItsFeedsLessWhatIsCoveredOrVouchedFor() throws Exception {
		answers.put("/aws.json", Answer.ok(FormatsTest.AWS));
		answers.put("/gcp.json", Answer.ok(FormatsTest.GCP));
		answers.put("/hosting.txt", Answer.ok("198.51.100.77\n192.0.2.200\n# a comment\n"));
		configure(feed("aws", "datacenter", "/aws.json", "aws", ""), feed("gcp", "datacenter", "/gcp.json", "prefixes", ""),
				feed("hosting", "datacenter", "/hosting.txt", "text", ""), feed("late", "datacenter", "/missing.txt", "text", ""),
				"never = [\"2001:db8:4000::/40\"]");
		awaitSettled("aws", "gcp", "hosting", "late");

		List<String> datacenter = list("datacenter");
		assertEquals(MARKER, datacenter.get(0));
		// aws: EC2, without the addresses of a health checker or CloudFront
		assertTrue(datacenter.contains("198.18.0.0/24"));
		assertTrue(datacenter.contains("2001:db8:1000::/40"));
		assertTrue("what is left of aws's 192.0.2.0/24 beside CloudFront's half", datacenter.contains("192.0.2.128/25"));
		assertTrue(datacenter.contains("198.51.100.0/22"));
		assertTrue(datacenter.contains("203.0.113.0/24"));
		assertFalse("aws's /24 lies in gcp's /22", datacenter.contains("198.51.100.0/24"));
		assertFalse("what is left of aws's 203.0.113.0/24 lies in gcp's", datacenter.contains("203.0.113.128/25"));
		assertFalse("hosting's address lies in gcp's /22", datacenter.contains("198.51.100.77"));
		assertFalse("hosting's address lies in aws's /25", datacenter.contains("192.0.2.200"));
		assertFalse("the operator vouches for all of the block", datacenter.contains("2001:db8:4000::/44"));
		assertTrue("a feed with nothing yet says so and contributes nothing: " + datacenter,
				datacenter.contains("# late: " + base + "/missing.txt - nothing fetched yet"));
		assertTrue(datacenter.contains("# aws: " + base + "/aws.json"));
		assertEquals(5, datacenter.stream().filter(line -> !line.startsWith("#")).count());

		FeederStatusResponse status = status();
		FeederStatusResponse.ListStatus l = status.list("datacenter");
		assertEquals(5, l.blocks());
		assertEquals("aws's /24 and the two pieces of its other /24, hosting's two addresses", 5, l.covered());
		assertEquals(1, l.protectedBlocks());
		assertEquals(List.of("aws", "gcp", "hosting", "late"), l.feeds());
		assertEquals("lists/datacenter.txt", l.file());
		assertNull(l.writeError());
		FeederStatusResponse.FeedStatus aws = status.feed("aws");
		assertEquals(6, aws.entries());
		assertEquals("1797349025", aws.token());
		assertEquals("aws", aws.format());
		assertNull(aws.lastError());
		assertEquals(1, aws.fetched());
		assertTrue("the next fetch is an hour away", aws.nextRunSeconds() > 3_000);
		assertEquals(-1, status.feed("late").entries());
		assertEquals("HTTP 404", status.feed("late").lastError());
		assertEquals(1, status.feed("late").failed());
	}

	@Test
	public void whatTheOperatorVouchesForIsCutOutOfABlockAndTheRestStays() throws Exception {
		answers.put("/a.txt", Answer.ok("198.51.100.0/24\n203.0.113.7\n2001:db8:1::/48\n"));
		configure(feed("a", "a", "/a.txt", "text", ""), "never = [\"198.51.100.128/26\", \"203.0.113.0/24\"]");
		awaitSettled("a");
		assertEquals(List.of("198.51.100.0/25", "198.51.100.192/26", "2001:db8:1::/48"), blocks("a"));
		assertEquals(2, status().list("a").protectedBlocks());
		assertEquals("the feed holds what its publisher gave", 3, status().feed("a").entries());

		// a reload with another never: the list follows, without a fetch
		int fetched = hits.get();
		configure(feed("a", "a", "/a.txt", "text", ""));
		assertEquals(List.of("198.51.100.0/24", "203.0.113.7", "2001:db8:1::/48"), blocks("a"));
		assertEquals(0, status().list("a").protectedBlocks());
		assertEquals(fetched, hits.get());
	}

	@Test
	public void aResultThatIsNotTheFeedsKeepsTheLastGoodOne() throws Exception {
		answers.put("/a.txt", Answer.ok("198.51.100.1\n198.51.100.2\n"));
		configure(feed("a", "a", "/a.txt", "text", ""));
		awaitSettled("a");
		List<String> good = list("a");
		assertTrue(good.contains("198.51.100.2"));

		Answer[] bad = { new Answer(500, "oops", null), new Answer(302, "", null), new Answer(404, "", null),
				Answer.ok("<html>maintenance</html>"), Answer.ok("198.51.100.1\nevil.example.com\n"),
				Answer.ok("198.51.100.1\n10.0.0.0/8\n"), Answer.ok("0.0.0.0/0\n"), Answer.ok("") };
		for (Answer answer : bad)
		{
			answers.put("/a.txt", answer);
			refreshAndWait("a");
			FeederStatusResponse.FeedStatus a = status().feed("a");
			assertNotNull("an error for " + answer, a.lastError());
			assertEquals("the list is kept after " + answer, good, list("a"));
			assertEquals(2, a.entries());
		}
		FeederStatusResponse.FeedStatus a = status().feed("a");
		assertEquals(bad.length, a.consecutiveFailures());
		assertEquals("no result at all: 500, 302, 404", 3, a.failed());
		assertEquals("a result not taken", 5, a.refused());

		answers.put("/a.txt", Answer.ok("203.0.113.9\n"));
		refreshAndWait("a");
		assertNull(status().feed("a").lastError());
		assertEquals(0, status().feed("a").consecutiveFailures());
		assertTrue(list("a").contains("203.0.113.9"));
		assertFalse(list("a").contains("198.51.100.2"));
	}

	@Test
	public void aFeedNotConfirmedForMaxAgeLeavesItsListAndComesBackWithASuccess() throws Exception {
		answers.put("/a.txt", Answer.ok("198.51.100.1\n"));
		answers.put("/b.txt", Answer.ok("203.0.113.1\n"));
		configure(feed("a", "mixed", "/a.txt", "text", ", max-age = 2h"), feed("b", "mixed", "/b.txt", "text", ", max-age = 30d"));
		awaitSettled("a", "b");
		assertTrue(list("mixed").contains("198.51.100.1"));
		assertFalse(status().feed("a").expired());
		assertEquals("2026-12-15T12:00:00Z", status().feed("a").validUntil());

		answers.put("/a.txt", new Answer(500, "", null));
		clock.advance(Duration.ofMinutes(119));
		plugin().sweep();
		assertTrue("still within max-age", list("mixed").contains("198.51.100.1"));

		clock.advance(Duration.ofMinutes(1));
		plugin().sweep();
		List<String> mixed = list("mixed");
		assertFalse("a's blocks are off the list: " + mixed, mixed.contains("198.51.100.1"));
		assertTrue("b's stay", mixed.contains("203.0.113.1"));
		assertTrue(mixed.toString(), mixed.stream().anyMatch(line -> line.startsWith("# a: ") && line.contains("EXPIRED")));
		assertTrue(status().feed("a").expired());
		assertFalse(status().feed("b").expired());
		assertEquals(1, status().list("mixed").blocks());

		// a fetch that fails changes nothing
		refreshAndWait("a");
		assertTrue(status().feed("a").expired());
		assertFalse(list("mixed").contains("198.51.100.1"));

		answers.put("/a.txt", Answer.ok("198.51.100.1\n"));
		refreshAndWait("a");
		assertFalse(status().feed("a").expired());
		assertTrue(list("mixed").contains("198.51.100.1"));
		assertTrue(list("mixed").contains("203.0.113.1"));
	}

	// ---- telling the node ----------------------------------------------------------------------------------------------

	@Test
	public void anExpiredFeedIsReportedToTheNodeOncePerChangeAndTakenBackWithASuccess() throws Exception {
		answers.put("/a.txt", Answer.ok("198.51.100.1\n"));
		answers.put("/b.txt", Answer.ok("203.0.113.1\n"));
		configure(feed("a", "mixed", "/a.txt", "text", ", max-age = 2h"), feed("b", "mixed", "/b.txt", "text", ", max-age = 30d"));
		awaitSettled("a", "b");
		assertEquals("a start says its own state, once - no fetch and no reload says it again", Collections.singletonList(null), told);
		assertNull(status().getHealth());

		answers.put("/a.txt", new Answer(500, "", null));
		clock.advance(Duration.ofMinutes(119));
		plugin().sweep();
		assertEquals("a feed that fails within its max-age is doing its job", 1, told.size());

		clock.advance(Duration.ofMinutes(1));
		plugin().sweep();
		assertEquals(2, told.size());
		assertEquals("1 feed is expired - its address blocks are off the list until a fetch succeeds: a (lists/mixed.txt,"
				+ " last confirmed 2026-12-15T10:00:00Z, max-age 2h)", told.get(1));
		assertEquals("status says what the node was told", told.get(1), status().getHealth());

		// nothing in the reason moves with the clock: an hour of sweeps is no further report
		for (int i = 0; i < 60; i++)
		{
			clock.advance(Duration.ofMinutes(1));
			plugin().sweep();
		}
		assertEquals(2, told.size());

		// a fetch that fails: the reason gains why
		refreshAndWait("a");
		await("the failure reported", () -> 3 == told.size());
		assertTrue(told.get(2), told.get(2).startsWith(told.get(1) + " - last error: "));

		answers.put("/a.txt", Answer.ok("198.51.100.1\n"));
		refreshAndWait("a");
		await("the report taken back", () -> 4 == told.size());
		assertNull(told.get(3));
		assertNull(status().getHealth());
	}

	@Test
	public void aFeedExpiredWhileThePluginWasStoppedIsReportedByTheNextStart() throws Exception {
		answers.put("/a.txt", Answer.ok("198.51.100.1\n"));
		configure(feed("a", "a", "/a.txt", "text", ", max-age = 2h"));
		awaitSettled("a");
		answers.put("/a.txt", new Answer(500, "", null));

		harness.stop(true);
		told.clear();
		clock.advance(Duration.ofHours(3));
		harness.start();   // the node forgot whatever was reported: this start states it again, before any fetch
		assertFalse(told.isEmpty());
		assertTrue(told.get(0), told.get(0).startsWith("1 feed is expired"));
		assertFalse(list("a").contains("198.51.100.1"));

		// and a reload - stop(false), start - says it once more: the node dropped the report with the stop
		awaitSettled("a");
		int before = told.size();
		harness.reload();
		assertTrue(told.size() > before);
		assertTrue(told.get(before), told.get(before).startsWith("1 feed is expired"));
	}

	@Test
	public void aReportNamesThreeExpiredFeedsAndCountsTheRest() throws Exception {
		String[] feeds = new String[5];
		for (int i = 0; i < 5; i++)
		{
			answers.put("/f" + i + ".txt", Answer.ok("198.51.100." + (i + 1) + "\n"));
			feeds[i] = feed("f" + i, (i < 4) ? "mixed" : "other", "/f" + i + ".txt", "text", ", max-age = 2h");
		}
		configure(feeds);
		awaitSettled("f0", "f1", "f2", "f3", "f4");
		clock.advance(Duration.ofHours(2));
		plugin().sweep();

		String reason = told.get(told.size() - 1);
		assertTrue(reason, reason.startsWith("5 feeds are expired - their address blocks are off the lists until a fetch"
				+ " succeeds: f0 (lists/mixed.txt, last confirmed 2026-12-15T10:00:00Z, max-age 2h); f1 ("));
		assertTrue(reason, reason.endsWith("; and 2 more (reputation-feeder-status has each)"));
		assertTrue("the node keeps 500 characters of a reason: " + reason.length(), reason.length() <= 500);
		assertFalse("a reason is one line", reason.contains("\n"));
	}

	/**
	 * The whole way, where the testkit is a 2.16.0 node's: what the plugin reports is what the node would show beside
	 * {@code degraded}. Against an older testkit there is no method to reach, and the tests above hold the plugin.
	 */
	@Test
	public void theNodeIsToldThroughPluginContextReportHealthWhereItHasIt() throws Exception {
		Assume.assumeTrue("PluginContext.reportHealth is a 2.16.0 node's", new NodeHealth().offered());
		java.lang.reflect.Method reportedHealth = TestPluginContext.class.getMethod("reportedHealth");
		assertTrue(status().isHealthReported());

		answers.put("/a.txt", Answer.ok("198.51.100.1\n"));
		configure(feed("a", "a", "/a.txt", "text", ", max-age = 2h"));
		awaitSettled("a");
		assertNull(reportedHealth.invoke(harness.context()));

		answers.put("/a.txt", new Answer(500, "", null));
		clock.advance(Duration.ofHours(2));
		plugin().sweep();
		assertEquals(status().getHealth(), reportedHealth.invoke(harness.context()));
		assertNotNull(reportedHealth.invoke(harness.context()));

		answers.put("/a.txt", Answer.ok("198.51.100.1\n"));
		refreshAndWait("a");
		await("the report taken back", () -> null == status().getHealth());
		assertNull(reportedHealth.invoke(harness.context()));
	}

	@Test
	public void anUnchangedFeedIsConfirmedAndTheListNotWrittenAgain() throws Exception {
		answers.put("/a.txt", new Answer(200, "198.51.100.1\n", "\"v1\""));
		configure(feed("a", "a", "/a.txt", "text", ", max-age = 2h"));
		awaitSettled("a");
		assertEquals("the first request is unconditional", "", ifNoneMatch.get("/a.txt"));
		List<String> written = list("a");
		FeederStatusResponse.FeedStatus first = status().feed("a");

		refreshAndWait("a");
		assertEquals("the validator is sent back", "\"v1\"", ifNoneMatch.get("/a.txt"));
		FeederStatusResponse.FeedStatus second = status().feed("a");
		assertEquals(1, second.fetched());
		assertEquals(1, second.unchanged());
		assertNull(second.lastError());
		assertNotEquals("a 304 confirms the result: it is good for another max-age", first.validUntil(), second.validUntil());
		assertEquals(first.lastChanged(), second.lastChanged());
		assertEquals(written, list("a"));

		// a publisher without validators: the same body again changes nothing either
		answers.put("/a.txt", Answer.ok("198.51.100.1\n"));
		refreshAndWait("a");
		assertEquals(2, status().feed("a").fetched());
		assertEquals(first.lastChanged(), status().feed("a").lastChanged());
		assertEquals(written, list("a"));

		// a 304 brings an expired feed back
		answers.put("/a.txt", new Answer(200, "198.51.100.1\n", "\"v2\""));
		refreshAndWait("a");
		clock.advance(Duration.ofHours(3));
		plugin().sweep();
		assertFalse(list("a").contains("198.51.100.1"));
		refreshAndWait("a");
		assertEquals(2, status().feed("a").unchanged());
		assertTrue(list("a").contains("198.51.100.1"));
	}

	@Test
	public void aListOverTheNodesLimitIsRefusedNeverTruncated() throws Exception {
		answers.put("/x.txt", Answer.ok(addresses(11, 50_000)));
		answers.put("/y.txt", Answer.ok(addresses(12, 50_000)));
		configure(feed("x", "big", "/x.txt", "text", ""));
		awaitSettled("x");
		List<String> withX = blocks("big");
		assertEquals(50_000, withX.size());
		assertEquals(50_000, status().list("big").blocks());

		configure(feed("x", "big", "/x.txt", "text", ""), feed("y", "big", "/y.txt", "text", ""));
		awaitSettled("y");
		assertEquals("y's result is held", 50_000, status().feed("y").entries());
		assertTrue(status().list("big").writeError(), status().list("big").writeError().contains("at most 100000"));
		assertEquals("the list keeps the blocks it had - none of y's, and not a part of them", withX, blocks("big"));
		assertEquals(50_000, status().list("big").blocks());
	}

	/** The list's entries, without its comments. */
	private List<String> blocks(String name) {
		return list(name).stream().filter(line -> !line.startsWith("#")).toList();
	}

	private static String addresses(int first, int count) {
		StringBuilder text = new StringBuilder(count * 14);
		for (int i = 0; i < count; i++)
			text.append(first).append('.').append(i >> 16).append('.').append((i >> 8) & 0xff).append('.').append(i & 0xff).append('\n');
		return text.toString();
	}

	// ---- start, stop, removal ----------------------------------------------------------------------------------------

	@Test
	public void shutdownEmptiesTheListsAndTheNextStartWritesThemBeforeAnyFetch() throws Exception {
		answers.put("/a.txt", Answer.ok("198.51.100.1\n198.51.100.2\n"));
		configure(feed("a", "a", "/a.txt", "text", ", max-age = 2h"));
		awaitSettled("a");
		assertTrue(list("a").contains("198.51.100.2"));
		int fetched = hits.get();

		// a reload keeps the list
		harness.reload();
		assertTrue(list("a").contains("198.51.100.2"));

		harness.stop(true);
		assertEquals(List.of(MARKER, "# emptied when the node shut down - written again when the plugin next starts"), list("a"));

		// another process on the same home: the list is back from the data directory, and nothing is fetched
		TestPluginContext context = new TestPluginContext(harness.manifest(), harness.context().frontcacheHome());
		ReputationFeederPlugin second = new ReputationFeederPlugin(clock, route, () -> 0.0);
		second.configure(PluginHarness.parseConfig(lastConfig, "conf/reputation-feeder.conf"));
		context.newScheduler();
		second.start(context);
		try {
			assertTrue(list("a").toString(), list("a").contains("198.51.100.2"));
			Thread.sleep(300);
			assertEquals("not due for an hour", fetched, hits.get());
			FeederStatusResponse.FeedStatus a = second.status(ReputationFeederPlugin.STATUS).feed("a");
			assertEquals(2, a.entries());
			assertTrue(a.nextRunSeconds() > 3_000);
		} finally {
			second.stop(true);
			context.cancelScheduledTasks();
		}

		// started again after the result ran out: its blocks stay off the list, and the feed is fetched at once
		clock.advance(Duration.ofHours(3));
		answers.put("/a.txt", Answer.ok("203.0.113.9\n"));
		ReputationFeederPlugin third = new ReputationFeederPlugin(clock, route, () -> 0.0);
		third.configure(PluginHarness.parseConfig(lastConfig, "conf/reputation-feeder.conf"));
		context.newScheduler();
		third.start(context);
		try {
			assertFalse("what ran out while stopped is not enforced", list("a").contains("198.51.100.2"));
			long deadline = System.currentTimeMillis() + 15_000;
			while (!list("a").contains("203.0.113.9") && System.currentTimeMillis() < deadline)
				Thread.sleep(20);
			assertTrue(list("a").toString(), list("a").contains("203.0.113.9"));
		} finally {
			third.stop(false);
			context.cancelScheduledTasks();
			context.close();
		}
	}

	@Test
	public void anOperatorsListIsNeverWrittenNorEmptied() throws Exception {
		harness.context().writeConfFile("lists/mine.txt", "# mine\n192.0.2.0/24\n");
		answers.put("/a.txt", Answer.ok("198.51.100.1\n"));
		configure(feed("a", "mine", "/a.txt", "text", ""));
		awaitSettled("a");
		assertEquals(List.of("# mine", "192.0.2.0/24"), list("mine"));
		assertNotNull("the list says why it was not written", status().list("mine").writeError());
		assertEquals("the feed's result is held all the same", 1, status().feed("a").entries());

		// the sweep tries again - and still leaves it
		plugin().sweep();
		assertEquals(List.of("# mine", "192.0.2.0/24"), list("mine"));

		harness.stop(true);
		assertEquals(List.of("# mine", "192.0.2.0/24"), list("mine"));
	}

	@Test
	public void aListNoFeedNamesAnyMoreIsEmptiedAndAMovedFeedIsNotFetchedAgain() throws Exception {
		answers.put("/a.txt", Answer.ok("198.51.100.1\n"));
		configure(feed("a", "one", "/a.txt", "text", ""));
		awaitSettled("a");
		assertTrue(list("one").contains("198.51.100.1"));
		int fetched = hits.get();

		configure(feed("a", "two", "/a.txt", "text", ""));
		assertEquals(List.of(MARKER, "# no feed of conf/reputation-feeder.conf names this list any more"), list("one"));
		assertTrue(list("two").contains("198.51.100.1"));
		Thread.sleep(200);
		assertEquals(fetched, hits.get());

		// a feed taken out of the config: its list is emptied too
		configure();
		assertFalse(list("two").contains("198.51.100.1"));
		assertEquals(MARKER, list("two").get(0));
		assertTrue(status().getFeeds().isEmpty());

		// another url for the same feed is another feed's result: dropped, and fetched at once
		answers.put("/other.txt", Answer.ok("203.0.113.9\n"));
		configure(feed("a", "one", "/other.txt", "text", ""));
		await("the new url", () -> list("one").contains("203.0.113.9"));
		assertFalse(list("one").contains("198.51.100.1"));
	}

	@Test
	public void withoutAConfigNothingIsFetchedAndNoFileWritten() throws Exception {
		Thread.sleep(200);
		assertEquals(0, hits.get());
		String[] lists = new File(harness.context().frontcacheHome(), "conf/lists").list();
		assertTrue(null == lists || 0 == lists.length);
		assertTrue(status().getFeeds().isEmpty());
		assertTrue(status().getLists().isEmpty());
		assertEquals(ActionResponse.RESPONSE_STATUS_ERROR, refresh(null).getResponseStatus());

		harness.stop(true);
		lists = new File(harness.context().frontcacheHome(), "conf/lists").list();
		assertTrue("a shutdown creates no list either", null == lists || 0 == lists.length);
	}

	// ---- being a good client ---------------------------------------------------------------------------------------------

	@Test
	public void thePresetsAreThePublishersWithTheirLimits() throws Exception {
		FeederConfig config = FeederConfig.parse(PluginHarness.parseConfig("feeds = [\n { source = tor-exits }\n { source = spamhaus-drop }\n"
				+ " { source = spamhaus-drop-v6, list = spamhaus-drop }\n { source = aws, list = datacenter }\n"
				+ " { source = gcp, list = datacenter }\n { source = spamhaus-drop, name = mirrored, url = \"https://mirror.example/drop.json\","
				+ " every = 1h }\n]", "conf/reputation-feeder.conf"));
		assertEquals(List.of("tor-exits", "spamhaus-drop", "datacenter", "mirrored"), config.lists());

		FeederConfig.Feed tor = config.feed("tor-exits");
		assertEquals("https://check.torproject.org/torbulkexitlist", tor.url().toString());
		assertEquals(FeederConfig.Format.TEXT, tor.format());
		assertEquals(Duration.ofHours(1), tor.every());
		assertEquals(Duration.ofDays(2), tor.maxAge());

		FeederConfig.Feed drop = config.feed("spamhaus-drop");
		assertEquals("https://www.spamhaus.org/drop/drop_v4.json", drop.url().toString());
		assertEquals(FeederConfig.Format.SPAMHAUS, drop.format());
		assertEquals("no more than once a day", Duration.ofHours(24), drop.every());
		assertEquals("automated downloads at least an hour apart", Duration.ofHours(1), drop.gap());
		assertEquals(Duration.ofDays(7), drop.maxAge());
		assertEquals(100, drop.minEntries());
		assertEquals("https://www.spamhaus.org/drop/drop_v6.json", config.feed("spamhaus-drop-v6").url().toString());
		assertEquals("spamhaus-drop", config.feed("spamhaus-drop-v6").list());

		FeederConfig.Feed aws = config.feed("aws");
		assertEquals("https://ip-ranges.amazonaws.com/ip-ranges.json", aws.url().toString());
		assertEquals(List.of("EC2"), aws.include());
		assertTrue(aws.except().containsAll(List.of("ROUTE53_HEALTHCHECKS", "CLOUDFRONT", "GLOBALACCELERATOR")));
		assertEquals(Duration.ofDays(30), aws.maxAge());
		assertEquals("https://www.gstatic.com/ipranges/cloud.json", config.feed("gcp").url().toString());
		assertEquals(FeederConfig.Format.PREFIXES, config.feed("gcp").format());

		// a mirror is the operator's own: the publisher's floor is not its
		FeederConfig.Feed mirrored = config.feed("mirrored");
		assertEquals(Duration.ofHours(1), mirrored.every());
		assertEquals(Duration.ofMinutes(1), mirrored.gap());
		assertEquals(FeederConfig.Format.SPAMHAUS, mirrored.format());

		assertTrue(FeederConfig.parse(PluginHarness.parseConfig("", "conf/reputation-feeder.conf")).feeds().isEmpty());

		// azure: Microsoft's page, which links to the file; a mirror is the file itself
		FeederConfig azures = FeederConfig.parse(PluginHarness.parseConfig("feeds = [\n { source = azure }\n"
				+ " { source = azure, name = mirrored, url = \"https://mirror.example/tags.json\" }\n]", "conf/reputation-feeder.conf"));
		FeederConfig.Feed azure = azures.feed("azure");
		assertEquals("https://www.microsoft.com/en-us/download/details.aspx?id=56519", azure.url().toString());
		assertTrue(azure.discover());
		assertEquals(FeederConfig.Format.AZURE, azure.format());
		assertEquals(List.of("AzureCloud"), azure.include());
		assertTrue(azure.except().containsAll(List.of("AzureFrontDoor.Frontend", "AzureFrontDoor.Backend", "AzureTrafficManager")));
		assertEquals(Duration.ofDays(30), azure.maxAge());
		assertFalse(azures.feed("mirrored").discover());
	}

	@Test
	public void aPublishersLimitHoldsOnARefreshARestartAndAReload() throws Exception {
		StringBuilder drop = new StringBuilder();
		for (int i = 0; i < 120; i++)
			drop.append("{\"cidr\":\"45.").append(i).append(".0.0/24\",\"sblid\":\"SBL").append(i).append("\",\"rir\":\"arin\"}\n");
		drop.append("{\"type\":\"metadata\",\"timestamp\":1797346604,\"size\":1,\"records\":120,"
				+ "\"copyright\":\"(c) 2026 The Example Project\",\"terms\":\"https://drop.example/terms/\"}\n");
		answers.put("/routed/www.spamhaus.org/drop/drop_v4.json", Answer.ok(drop.toString()));

		configure("{ source = spamhaus-drop }", "{ source = tor-exits }");
		awaitSettled("spamhaus-drop", "tor-exits");
		List<String> list = list("spamhaus-drop");
		assertTrue(list.contains("45.119.0.0/24"));
		assertTrue("the copyright and its date stay with the data: " + list.subList(0, 4),
				list.contains("# (c) 2026 The Example Project - 2026-12-15T14:56:44Z - https://drop.example/terms/"));
		assertEquals("frontcache-reputation-feeder/" + harness.manifest().version(), userAgent);
		assertEquals("spamhaus-drop", status().feed("spamhaus-drop").source());
		int fetched = hits.get();

		// asked again at once, and 59 minutes later: refused without a request
		ActionResponse refused = refresh("spamhaus-drop");
		assertEquals(ActionResponse.RESPONSE_STATUS_ERROR, refused.getResponseStatus());
		assertTrue(refused.getErrorDescription(), refused.getErrorDescription().contains("not fetched again before 2026-12-15T11:00:00Z"));
		assertEquals("2026-12-15T11:00:00Z", status().feed("spamhaus-drop").notBefore());
		clock.advance(Duration.ofMinutes(59));
		assertEquals(ActionResponse.RESPONSE_STATUS_ERROR, refresh("spamhaus-drop").getResponseStatus());
		Thread.sleep(200);
		assertEquals(fetched, hits.get());

		// a refresh of every feed fetches the one that may be, and says which was not
		FeederStatusResponse both = (FeederStatusResponse) refresh(null);
		assertEquals(ActionResponse.RESPONSE_STATUS_OK, both.getResponseStatus());
		assertEquals(1, both.getNotes().size());
		assertTrue(both.getNotes().get(0).startsWith("spamhaus-drop was last attempted"));
		await("tor-exits again", () -> hits.get() == fetched + 1 && settled("tor-exits"));

		// tor-exits never succeeded (the server has no such list): a reload does not try it again within its gap
		assertNotNull(status().feed("tor-exits").lastError());
		harness.reload();
		Thread.sleep(300);
		assertEquals(fetched + 1, hits.get());
		long next = status().feed("tor-exits").nextRunSeconds();
		assertTrue("ten minutes after the last attempt, not now: " + next, next > 500 && next <= 600);
		assertTrue("a day after the last success: " + status().feed("spamhaus-drop").nextRunSeconds(),
				status().feed("spamhaus-drop").nextRunSeconds() > 23 * 3_600 - 60);

		// past the hour a refresh is taken
		clock.advance(Duration.ofMinutes(2));
		assertEquals(ActionResponse.RESPONSE_STATUS_OK, refresh("spamhaus-drop").getResponseStatus());
		await("spamhaus-drop again", () -> hits.get() == fetched + 2);
	}

	// ---- azure: a page that links to the file ---------------------------------------------------------------------------

	private static final String AZURE_PAGE = "/routed/www.microsoft.com/en-us/download/details.aspx";
	private static final String AZURE_FILES = "https://download.microsoft.com/download/7/1/d/71d8/ServiceTags_Public_";

	private static String page(String... dates) {
		StringBuilder html = new StringBuilder("<html><body><a href=\"https://www.example.com/ServiceTags_Public_20991231.json\">ad</a>");
		for (String date : dates)
			html.append("<a href=\"").append(AZURE_FILES).append(date).append(".json\">Download</a>");
		return html.append("</body></html>").toString();
	}

	private static String file(String date) {
		return "/routed/download.microsoft.com/download/7/1/d/71d8/ServiceTags_Public_" + date + ".json";
	}

	@Test
	public void azuresFileIsFoundOnMicrosoftsPageAndFetchedOnlyWhenItIsANewOne() throws Exception {
		answers.put(AZURE_PAGE, Answer.ok(page("20261130", "20261207")));
		answers.put(file("20261207"), Answer.ok(FormatsTest.AZURE));
		configure("{ source = azure, min-entries = 1 }");
		awaitSettled("azure");
		assertNull(status().feed("azure").lastError(), status().feed("azure").lastError());
		assertEquals(List.of("198.51.100.0/24", "203.0.113.128/25", "203.0.113.0/26", "2001:db8:6000::/37", "2001:db8:6c00::/38",
				"2001:db8:6a00::/39", "2001:db8:6900::/40"), blocks("azure"));
		assertEquals("430 ServiceTags_Public_20261207.json", status().feed("azure").token());
		assertEquals("the page and the newest file - never the older one, never another host's", 2, hits.get());

		// the same file on the page again: confirmed, and not downloaded
		String validUntil = status().feed("azure").validUntil();
		clock.advance(Duration.ofMinutes(11));
		assertEquals(ActionResponse.RESPONSE_STATUS_OK, refresh("azure").getResponseStatus());
		await("the page again", () -> 3 == hits.get() && settled("azure"));
		assertEquals(1, status().feed("azure").unchanged());
		assertEquals(1, status().feed("azure").fetched());
		assertNotEquals(validUntil, status().feed("azure").validUntil());

		// a newer file: fetched
		answers.put(AZURE_PAGE, Answer.ok(page("20261207", "20261214")));
		answers.put(file("20261214"), Answer.ok(FormatsTest.AZURE.replace("\"changeNumber\": 430", "\"changeNumber\": 431")
				.replace("\"198.51.100.0/24\", \"203.0.113.0/24\"", "\"198.51.100.0/23\", \"203.0.113.0/24\"")));
		clock.advance(Duration.ofMinutes(11));
		refresh("azure");
		await("the new file", () -> blocks("azure").contains("198.51.100.0/23"));
		awaitSettled("azure");
		assertEquals("431 ServiceTags_Public_20261214.json", status().feed("azure").token());
		assertEquals(5, hits.get());

		// a page without the link (a redesign): the feed keeps what it holds, and says what to do
		List<String> held = blocks("azure");
		answers.put(AZURE_PAGE, Answer.ok("<html>Download <a href=\"/en-us/download/confirmation.aspx?id=56519\">here</a></html>"));
		clock.advance(Duration.ofMinutes(11));
		refresh("azure");
		await("an error", () -> null != status().feed("azure").lastError() && settled("azure"));
		assertTrue(status().feed("azure").lastError(), status().feed("azure").lastError().contains("no ServiceTags_Public link on the page"));
		assertEquals(1, status().feed("azure").refused());
		assertEquals(held, blocks("azure"));
		assertEquals(6, hits.get());

		// a mirror is the file itself: no page is read
		answers.put("/mirror/tags.json", Answer.ok(FormatsTest.AZURE));
		configure("{ source = azure, url = \"" + base + "/mirror/tags.json\", min-entries = 1 }");
		await("the mirror", () -> blocks("azure").contains("198.51.100.0/24") && settled("azure"));
		assertEquals("430", status().feed("azure").token());
		assertEquals(7, hits.get());
	}

	// ---- lookup, meters ------------------------------------------------------------------------------------------------

	private FeederLookupResponse lookup(String address) throws IOException {
		return (FeederLookupResponse) harness.call(FakeManagementRequest.of(ReputationFeederPlugin.LOOKUP).parameter("address", address));
	}

	@Test
	public void aLookupNamesTheFeedsTheBlocksAndWhatTheSourceSaysOfThem() throws Exception {
		answers.put("/drop.json", Answer.ok(FormatsTest.DROP));
		answers.put("/aws.json", Answer.ok(FormatsTest.AWS));
		configure(feed("drop", "drop", "/drop.json", "spamhaus", ", max-age = 2h"), feed("aws", "datacenter", "/aws.json", "aws", ""),
				"never = [\"198.18.0.7\"]");
		awaitSettled("drop", "aws");

		// one address, two feeds: a listing's id from one, a region and service from the other
		FeederLookupResponse both = lookup("198.51.100.9");
		assertEquals(ActionResponse.RESPONSE_STATUS_OK, both.getResponseStatus());
		assertEquals("198.51.100.9", both.getAddress());
		assertEquals(List.of(new FeederLookupResponse.Hit("drop", null, "lists/drop.txt", "198.51.100.0/24", "SBL000001", true, null),
				new FeederLookupResponse.Hit("aws", null, "lists/datacenter.txt", "198.51.100.0/24", "eu-west-1 EC2", true, null)),
				both.getHits());
		assertEquals("SBL000003", lookup("2001:db8:5000::1").getHits().get(0).label());

		// a health checker's address was cut out of aws's block: only the other feed holds it
		assertEquals(List.of("drop"), lookup("203.0.113.70").getHits().stream().map(FeederLookupResponse.Hit::feed).toList());
		assertEquals(List.of("203.0.113.0/25", "203.0.113.0/26"),
				lookup("203.0.113.7").getHits().stream().map(FeederLookupResponse.Hit::block).toList());
		assertTrue("CloudFront's half of aws's block is held by no feed", lookup("192.0.2.1").getHits().isEmpty());

		// held by the feed, and vouched for: not on the list
		FeederLookupResponse vouched = lookup("198.18.0.7");
		assertEquals(1, vouched.getHits().size());
		assertFalse(vouched.getHits().get(0).listed());
		assertTrue(vouched.getHits().get(0).note(), vouched.getHits().get(0).note().contains("never"));
		assertTrue(lookup("198.18.0.8").getHits().get(0).listed());

		// an expired feed's block is named, and not listed
		clock.advance(Duration.ofHours(3));
		plugin().sweep();
		FeederLookupResponse expired = lookup("198.51.100.9");
		assertFalse(expired.getHits().get(0).listed());
		assertTrue(expired.getHits().get(0).note().contains("expired"));
		assertTrue("aws is good for a week", expired.getHits().get(1).listed());

		for (String bad : List.of("", "example.com", "198.51.100.0/24", "198.51.100"))
			assertEquals("'" + bad + "'", ActionResponse.RESPONSE_STATUS_ERROR, harness.call(FakeManagementRequest
					.of(ReputationFeederPlugin.LOOKUP).parameter("address", bad)).getResponseStatus());
		assertEquals(ActionResponse.RESPONSE_STATUS_ERROR, harness.call(ReputationFeederPlugin.LOOKUP).getResponseStatus());

		// the labels are kept with the feed's result: another process on the same home still has them
		harness.stop(true);
		TestPluginContext context = new TestPluginContext(harness.manifest(), harness.context().frontcacheHome());
		ReputationFeederPlugin second = new ReputationFeederPlugin(clock, route, () -> 0.0);
		second.configure(PluginHarness.parseConfig(lastConfig, "conf/reputation-feeder.conf"));
		context.newScheduler();
		second.start(context);
		try {
			FeederLookupResponse again = (FeederLookupResponse) second.managementActions().get(ReputationFeederPlugin.LOOKUP)
					.handle(FakeManagementRequest.of(ReputationFeederPlugin.LOOKUP).parameter("address", "203.0.113.200"));
			assertEquals(List.of(new FeederLookupResponse.Hit("aws", null, "lists/datacenter.txt", "203.0.113.128/25", "us-east-1 EC2",
					true, null)), again.getHits());
		} finally {
			second.stop(true);
			context.close();
		}
	}

	@Test
	public void theMetersAreReadAtScrapeTimeAndFollowTheConfig() throws Exception {
		io.micrometer.core.instrument.simple.SimpleMeterRegistry registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
		plugin().bindMeters(registry);   // before any feed is configured, as a node's exporter may
		assertTrue(registry.getMeters().isEmpty());

		answers.put("/a.txt", Answer.ok("198.51.100.0/24\n203.0.113.7\n"));
		configure(feed("a", "one", "/a.txt", "text", ", max-age = 2h"), feed("late", "one", "/missing.txt", "text", ""),
				"never = [\"198.51.100.9\"]");
		awaitSettled("a", "late");
		assertEquals(2, registry.get("reputation.feed.entries").tag("feed", "a").gauge().value(), 0);
		assertEquals(0, registry.get("reputation.feed.entries").tag("feed", "late").gauge().value(), 0);
		assertEquals(0, registry.get("reputation.feed.age.seconds").tag("feed", "a").gauge().value(), 0);
		assertTrue("nothing held has no age", Double.isNaN(registry.get("reputation.feed.age.seconds").tag("feed", "late").gauge().value()));
		assertEquals(1, registry.get("reputation.feed.fetches").tag("feed", "a").tag("outcome", "ok").functionCounter().count(), 0);
		assertEquals(1, registry.get("reputation.feed.fetches").tag("feed", "late").tag("outcome", "failed").functionCounter().count(), 0);
		assertEquals(0, registry.get("reputation.feed.fetches").tag("feed", "a").tag("outcome", "refused").functionCounter().count(), 0);
		assertEquals("a /24 without one address is eight blocks, and the single address", 9,
				registry.get("reputation.list.blocks").tag("list", "one").gauge().value(), 0);
		assertEquals(1, registry.get("reputation.list.protected").tag("list", "one").gauge().value(), 0);

		clock.advance(Duration.ofSeconds(90));
		assertEquals(90, registry.get("reputation.feed.age.seconds").tag("feed", "a").gauge().value(), 0);
		assertEquals(0, registry.get("reputation.feed.expired").tag("feed", "a").gauge().value(), 0);
		clock.advance(Duration.ofHours(2));
		plugin().sweep();
		assertEquals(1, registry.get("reputation.feed.expired").tag("feed", "a").gauge().value(), 0);
		assertEquals(0, registry.get("reputation.list.blocks").tag("list", "one").gauge().value(), 0);

		// a reload: series of a feed and a list the config no longer names go, the new ones come
		configure(feed("a", "two", "/a.txt", "text", ", max-age = 2h"));
		assertNull(registry.find("reputation.feed.entries").tag("feed", "late").gauge());
		assertNull(registry.find("reputation.list.blocks").tag("list", "one").gauge());
		assertNotNull(registry.find("reputation.list.blocks").tag("list", "two").gauge());
		assertEquals("a feed's three gauges and four counters, a list's two gauges", 7 + 2, registry.getMeters().size());

		// a registry that is not Micrometer's: no meters, and nothing else stops
		plugin().bindMeters("not a registry");
		assertNotNull(status().feed("a"));
	}

	@Test
	public void refreshNeedsTheWriteGateAndAFeedThatExists() throws Exception {
		answers.put("/a.txt", Answer.ok("198.51.100.1\n"));
		configure(feed("a", "a", "/a.txt", "text", ""));
		awaitSettled("a");
		ActionResponse ungated = harness.call(FakeManagementRequest.of(ReputationFeederPlugin.REFRESH));
		assertEquals(ActionResponse.RESPONSE_STATUS_ERROR, ungated.getResponseStatus());
		assertEquals(ActionResponse.RESPONSE_STATUS_ERROR, refresh("nope").getResponseStatus());
		assertEquals(ActionResponse.RESPONSE_STATUS_OK, harness.call(ReputationFeederPlugin.STATUS).getResponseStatus());
	}
}
