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

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.frontcache.plugin.PluginConfigException;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigObject;
import com.typesafe.config.ConfigValue;
import com.typesafe.config.ConfigValueType;

/**
 * {@code conf/reputation-feeder.conf}, read whole or refused whole. Absent, or without {@code feeds}, the plugin
 * fetches nothing and writes nothing.
 *
 * <pre>
 * feeds = [
 *   { source = tor-exits }                                # lists/tor-exits.txt
 *   { source = spamhaus-drop }                            # lists/spamhaus-drop.txt
 *   { source = spamhaus-drop-v6, list = spamhaus-drop }   # the same list
 *   { source = aws, list = datacenter }                   # lists/datacenter.txt = the three together
 *   { source = gcp, list = datacenter }
 *   { source = azure, list = datacenter }
 *   { name = hosting, list = datacenter, url = "https://mirror.example/hosting.txt", format = text }
 * ]
 * never = ["203.0.113.0/24", "2001:db8:40::/48"]   # no list may share an address with these
 * timeout = 30s
 * </pre>
 *
 * A feed is a {@code source} (a preset: its URL, format, schedule and bounds) or a {@code name}, {@code url} and
 * {@code format} of its own. Several feeds may name one {@code list}: the list is their union.
 */
record FeederConfig(List<Feed> feeds, List<Block> never, Duration timeout) {

	/** How a feed's body is read. Each has its own size cap: a text list of addresses is small, a cloud's file is not. */
	enum Format {
		/** One address or CIDR block per line; {@code #} and {@code ;} start a comment, also after an entry. */
		TEXT("text", 2 * 1024 * 1024),
		/** {@code {"prefixes":[{"ipv4Prefix":"..."},{"ipv6Prefix":"..."}]}} - Google's, Bing's, Apple's, OpenAI's. */
		PREFIXES("prefixes", 16 * 1024 * 1024),
		/** AWS's {@code ip-ranges.json}: {@code prefixes[].ip_prefix} and {@code ipv6_prefixes[].ipv6_prefix}, by service. */
		AWS("aws", 16 * 1024 * 1024),
		/** Spamhaus DROP: one JSON object per line, the last one the metadata record. */
		SPAMHAUS("spamhaus", 2 * 1024 * 1024),
		/** Azure's service tags file: {@code values[].properties.addressPrefixes}, by tag name. */
		AZURE("azure", 16 * 1024 * 1024);

		private final String key;
		private final int maxBytes;

		Format(String key, int maxBytes) {
			this.key = key;
			this.maxBytes = maxBytes;
		}

		String key() {
			return key;
		}

		int maxBytes() {
			return maxBytes;
		}

		static Format of(String key) {
			for (Format format : values())
				if (format.key.equals(key))
					return format;
			return null;
		}
	}

	/**
	 * A source the plugin knows: where it is published, how it is read, how often, and what a result must look like.
	 *
	 * @param floor    the shortest {@code every} a config may ask for while the URL is the publisher's own
	 * @param gap      the shortest time between two attempts of any kind - schedule, restart, reload, manual refresh
	 * @param discover the URL is a page that links to the file, whose own address changes with every publication
	 */
	record Preset(String name, String url, Format format, Duration every, Duration floor, Duration gap, Duration maxAge,
			int minEntries, int maxEntries, boolean discover) {
	}

	/**
	 * AWS services whose addresses never go on a list of rented machines, whatever {@code services} names - they are
	 * cut out of the blocks taken: the Route 53 health checkers are very often the operator's own, and CloudFront's
	 * and Global Accelerator's addresses are proxies with visitors behind them.
	 */
	static final List<String> AWS_EXCEPT = List.of("ROUTE53_HEALTHCHECKS", "ROUTE53_HEALTHCHECKS_PUBLISHING", "CLOUDFRONT",
			"CLOUDFRONT_ORIGIN_FACING", "GLOBALACCELERATOR");
	static final List<String> AWS_SERVICES = List.of("EC2");

	/**
	 * Azure tags cut out the same way: Front Door's addresses are proxies with visitors behind them (its {@code Backend}
	 * ones are what a node behind Front Door sees every visitor as), Traffic Manager's and Application Insights'
	 * availability tests are probes that are very often the operator's own.
	 */
	static final List<String> AZURE_EXCEPT = List.of("AzureFrontDoor.Frontend", "AzureFrontDoor.Backend",
			"AzureFrontDoor.FirstParty", "AzureTrafficManager", "ApplicationInsightsAvailability");
	/** Every datacenter public address of the public cloud. */
	static final List<String> AZURE_TAGS = List.of("AzureCloud");

	/** Spamhaus: "automated downloads must be at least one hour apart", and no more than one download a day. */
	static final Map<String, Preset> PRESETS = presets(
			new Preset("tor-exits", "https://check.torproject.org/torbulkexitlist", Format.TEXT, Duration.ofHours(1),
					Duration.ofMinutes(30), Duration.ofMinutes(10), Duration.ofDays(2), 200, 10_000, false),
			new Preset("spamhaus-drop", "https://www.spamhaus.org/drop/drop_v4.json", Format.SPAMHAUS, Duration.ofHours(24),
					Duration.ofHours(24), Duration.ofHours(1), Duration.ofDays(7), 100, 10_000, false),
			new Preset("spamhaus-drop-v6", "https://www.spamhaus.org/drop/drop_v6.json", Format.SPAMHAUS,
					Duration.ofHours(24), Duration.ofHours(24), Duration.ofHours(1), Duration.ofDays(7), 1, 10_000, false),
			new Preset("aws", "https://ip-ranges.amazonaws.com/ip-ranges.json", Format.AWS, Duration.ofHours(24),
					Duration.ofHours(1), Duration.ofMinutes(10), Duration.ofDays(30), 500, 50_000, false),
			new Preset("gcp", "https://www.gstatic.com/ipranges/cloud.json", Format.PREFIXES, Duration.ofHours(24),
					Duration.ofHours(1), Duration.ofMinutes(10), Duration.ofDays(30), 100, 50_000, false),
			// the file is ServiceTags_Public_<yyyyMMdd>.json at an address that changes weekly: this page links to it
			new Preset("azure", "https://www.microsoft.com/en-us/download/details.aspx?id=56519", Format.AZURE,
					Duration.ofHours(24), Duration.ofHours(1), Duration.ofMinutes(10), Duration.ofDays(30), 500, 50_000, true));

	private static Map<String, Preset> presets(Preset... presets) {
		Map<String, Preset> map = new LinkedHashMap<>();
		for (Preset preset : presets)
			map.put(preset.name(), preset);
		return java.util.Collections.unmodifiableMap(map);
	}

	/**
	 * One feed.
	 *
	 * @param source     the preset's name, or null for a feed written out
	 * @param discover   the URL is the publisher's page linking to the file (see {@link Preset}); false for a mirror
	 * @param gap        the shortest time between two attempts (see {@link Preset})
	 * @param minEntries a result with fewer blocks after the filters is refused - most often a renamed service
	 * @param maxEntries a result with more is refused - a list that explodes is how a poisoned feed blocks a country
	 * @param include    what of the file is taken: AWS {@code services}, Azure {@code tags}
	 * @param except     whose addresses are cut out of that: AWS {@code except-services}, Azure {@code except-tags}
	 */
	record Feed(String name, String source, URI url, boolean discover, Format format, String list, Duration every,
			Duration maxAge, Duration gap, int minEntries, int maxEntries, List<String> include, List<String> except,
			List<String> regions, List<String> scopes) {

		/** What a kept result was read from and with: when it differs, the result is another feed's and is dropped. */
		String shape() {
			return url + " " + format.key() + " include=" + include + " except=" + except + " regions=" + regions
					+ " scopes=" + scopes;
		}
	}

	static final Duration DEFAULT_EVERY = Duration.ofHours(24);
	static final Duration MIN_EVERY = Duration.ofMinutes(1);
	static final Duration MAX_EVERY = Duration.ofDays(30);
	static final Duration DEFAULT_MAX_AGE = Duration.ofDays(7);
	static final Duration MAX_MAX_AGE = Duration.ofDays(365);
	static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);
	static final int HARD_MAX_ENTRIES = 50_000;
	static final int MAX_FEEDS = 32;
	static final int MAX_LISTS = 8;
	static final int MAX_NEVER = 200;
	static final int MAX_FILTER = 64;

	/** {@code PluginContext.writeList}'s name rule. */
	static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");
	/** A service, region or scope as the publishers write them. */
	static final Pattern FILTER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");

	private static final Set<String> KEYS = Set.of("feeds", "never", "timeout");
	private static final Set<String> FEED_KEYS = Set.of("source", "name", "url", "format", "list", "every", "max-age",
			"min-entries", "max-entries", "services", "except-services", "regions", "scopes", "tags", "except-tags");
	private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "[::1]", "::1");

	static FeederConfig none() {
		return new FeederConfig(List.of(), List.of(), DEFAULT_TIMEOUT);
	}

	Feed feed(String name) {
		for (Feed feed : feeds)
			if (feed.name().equals(name))
				return feed;
		return null;
	}

	/** The lists the feeds keep, in the order first named. */
	List<String> lists() {
		Set<String> lists = new LinkedHashSet<>();
		for (Feed feed : feeds)
			lists.add(feed.list());
		return List.copyOf(lists);
	}

	List<Feed> feedsOf(String list) {
		return feeds.stream().filter(feed -> feed.list().equals(list)).toList();
	}

	/** @throws PluginConfigException with every reason, at once */
	static FeederConfig parse(Config config) throws PluginConfigException {
		List<String> reasons = new ArrayList<>();
		for (String key : config.root().keySet())
			if (!KEYS.contains(key))
				reasons.add("unknown key '" + key + "' - reputation-feeder.conf has feeds, never and timeout");

		Duration timeout = duration(config, "timeout", "", DEFAULT_TIMEOUT, Duration.ofSeconds(1), Duration.ofMinutes(5),
				"1s..5m", reasons);

		List<Block> never = new ArrayList<>();
		List<String> neverTexts = strings(config, "never", "", MAX_NEVER, null, reasons);
		for (String text : neverTexts)
		{
			Block block = Block.parse(text);
			if (null == block)
				reasons.add("never: '" + text + "' is not an address or a CIDR block (quote one with a colon)");
			else
				never.add(block);
		}

		List<Feed> feeds = new ArrayList<>();
		if (config.hasPath("feeds"))
		{
			ConfigValue value = config.getValue("feeds");
			if (value.valueType() != ConfigValueType.LIST)
				reasons.add("feeds must be a list of { source } or { name, url, format }");
			else
			{
				Set<String> names = new LinkedHashSet<>();
				int i = 0;
				for (ConfigValue entry : config.getList("feeds"))
				{
					i++;
					if (entry.valueType() != ConfigValueType.OBJECT)
					{
						reasons.add("feeds[" + i + "] must be an object { source } or { name, url, format }");
						continue;
					}
					Feed feed = feed(((ConfigObject) entry).toConfig(), i, reasons);
					if (null != feed && !names.add(feed.name()))
						reasons.add("feeds[" + i + "]: a second feed named '" + feed.name() + "' - give one a name of its own");
					else if (null != feed)
						feeds.add(feed);
				}
				if (i > MAX_FEEDS)
					reasons.add("feeds names more than " + MAX_FEEDS);
			}
		}
		Set<String> lists = new LinkedHashSet<>();
		for (Feed feed : feeds)
			lists.add(feed.list());
		if (lists.size() > MAX_LISTS)
			reasons.add("the feeds keep " + lists.size() + " lists - at most " + MAX_LISTS);

		if (!reasons.isEmpty())
			throw new PluginConfigException(reasons);
		return new FeederConfig(List.copyOf(feeds), List.copyOf(never), timeout);
	}

	private static Feed feed(Config c, int i, List<String> reasons) {
		String at = "feeds[" + i + "]";
		int before = reasons.size();
		for (String key : c.root().keySet())
			if (!FEED_KEYS.contains(key))
				reasons.add(at + ": unknown key '" + key + "' - a feed has " + String.join(", ", new java.util.TreeSet<>(FEED_KEYS)));

		Preset preset = null;
		String source = null;
		if (c.hasPath("source"))
		{
			source = text(c, "source");
			preset = PRESETS.get(source);
			if (null == preset)
				reasons.add(at + ": unknown source '" + source + "' - the sources are " + String.join(", ", PRESETS.keySet()));
			if (c.hasPath("format"))
				reasons.add(at + ": format with a source - the source has a format");
		}
		else
		{
			if (!c.hasPath("name"))
				reasons.add(at + ": a feed needs a source, or a name, a url and a format");
			if (!c.hasPath("url"))
				reasons.add(at + ": url is missing - a feed without a source names where to fetch");
			if (!c.hasPath("format"))
				reasons.add(at + ": format is missing - text, prefixes, aws, azure or spamhaus");
		}

		String name = c.hasPath("name") ? text(c, "name") : source;
		if (null != name && !NAME.matcher(name).matches())
			reasons.add(at + ": name '" + name + "' must match " + NAME.pattern());
		String list = c.hasPath("list") ? text(c, "list") : name;
		if (c.hasPath("list") && !NAME.matcher(list).matches())
			reasons.add(at + ": list '" + list + "' must match " + NAME.pattern() + " - conf/lists/<list>.txt");

		Format format = (null != preset) ? preset.format() : null;
		if (null == source && c.hasPath("format"))
		{
			format = Format.of(text(c, "format"));
			if (null == format)
				reasons.add(at + ": format '" + text(c, "format") + "' is not text, prefixes, aws, azure or spamhaus");
		}

		URI url = (null != preset) ? URI.create(preset.url()) : null;
		boolean publishers = null != preset;   // the URL is the publisher's own: its floors apply
		if (c.hasPath("url"))
		{
			publishers = false;
			try {
				url = new URI(text(c, "url"));
				String scheme = (null == url.getScheme()) ? "" : url.getScheme().toLowerCase(Locale.ROOT);
				String host = (null == url.getHost()) ? null : url.getHost().toLowerCase(Locale.ROOT);
				if (null == host || null != url.getRawUserInfo())
					reasons.add(at + ": url must be an absolute https URL with a host and no user info");
				else if ("http".equals(scheme) && !LOOPBACK.contains(host))
					reasons.add(at + ": url must be https - plain http only to a loopback host");
				else if (!"https".equals(scheme) && !"http".equals(scheme))
					reasons.add(at + ": url must be https");
				else if (null != preset && url.toString().equals(preset.url()))
					publishers = true;
			} catch (Exception e) {
				reasons.add(at + ": url is not a URL");
			}
		}

		Duration floor = publishers ? preset.floor() : MIN_EVERY;
		Duration gap = publishers ? preset.gap() : MIN_EVERY;
		Duration every = duration(c, "every", at + ": ", (null != preset) ? preset.every() : DEFAULT_EVERY, floor, MAX_EVERY,
				text(floor) + "..30d" + (publishers ? " for " + source + " at its publisher" : ""), reasons);
		Duration defaultMaxAge = (null != preset) ? preset.maxAge() : DEFAULT_MAX_AGE;
		if (defaultMaxAge.compareTo(every.multipliedBy(2)) < 0)
			defaultMaxAge = every.multipliedBy(2);
		Duration maxAge = duration(c, "max-age", at + ": ", defaultMaxAge, every.multipliedBy(2), MAX_MAX_AGE,
				"twice every (" + text(every.multipliedBy(2)) + ") ..365d", reasons);

		int maxEntries = number(c, "max-entries", at, (null != preset) ? preset.maxEntries() : HARD_MAX_ENTRIES, 1,
				HARD_MAX_ENTRIES, reasons);
		int minEntries = number(c, "min-entries", at, (null != preset) ? preset.minEntries() : 1, 1, HARD_MAX_ENTRIES,
				reasons);
		if (minEntries > maxEntries)
			reasons.add(at + ": min-entries " + minEntries + " is over max-entries " + maxEntries);

		boolean aws = Format.AWS == format;
		boolean azure = Format.AZURE == format;
		boolean prefixes = Format.PREFIXES == format;
		List<String> services = strings(c, "services", at + ": ", MAX_FILTER, FILTER, reasons);
		List<String> exceptServices = strings(c, "except-services", at + ": ", MAX_FILTER, FILTER, reasons);
		List<String> tags = strings(c, "tags", at + ": ", MAX_FILTER, FILTER, reasons);
		List<String> exceptTags = strings(c, "except-tags", at + ": ", MAX_FILTER, FILTER, reasons);
		List<String> regions = strings(c, "regions", at + ": ", MAX_FILTER, FILTER, reasons);
		List<String> scopes = strings(c, "scopes", at + ": ", MAX_FILTER, FILTER, reasons);
		if (null != format)
		{
			for (String key : List.of("services", "except-services", "regions"))
				if (c.hasPath(key) && !aws)
					reasons.add(at + ": " + key + " is the aws format's - this feed is " + format.key());
			for (String key : List.of("tags", "except-tags"))
				if (c.hasPath(key) && !azure)
					reasons.add(at + ": " + key + " is the azure format's - this feed is " + format.key());
			if (c.hasPath("scopes") && !prefixes)
				reasons.add(at + ": scopes is the prefixes format's - this feed is " + format.key());
		}
		List<String> include = List.of();
		List<String> except = List.of();
		if (aws || azure)
		{
			String includeKey = aws ? "services" : "tags";
			String exceptKey = aws ? "except-services" : "except-tags";
			include = c.hasPath(includeKey) ? (aws ? services : tags) : (aws ? AWS_SERVICES : AZURE_TAGS);
			except = c.hasPath(exceptKey) ? (aws ? exceptServices : exceptTags) : (aws ? AWS_EXCEPT : AZURE_EXCEPT);
			if (include.isEmpty())
				reasons.add(at + ": " + includeKey + " is empty - name what to list, e.g. [" + (aws ? "EC2" : "AzureCloud") + "]");
			for (String taken : include)
				if (except.contains(taken))
					reasons.add(at + ": " + taken + " is in " + includeKey + " and in " + exceptKey
							+ (c.hasPath(exceptKey) ? "" : " (the default - write " + exceptKey + " to list it)"));
		}
		// a page that links to the file is the publisher's own; a URL of the operator's is the file itself
		boolean discover = publishers && preset.discover();

		return (reasons.size() == before) ? new Feed(name, source, url, discover, format, list, every, maxAge, gap,
				minEntries, maxEntries, List.copyOf(include), List.copyOf(except), List.copyOf(regions), List.copyOf(scopes))
				: null;
	}

	private static String text(Config c, String key) {
		return String.valueOf(c.getValue(key).unwrapped()).strip();
	}

	/** A duration as the config writes it: {@code 24h}, {@code 30m}, {@code 90s}. */
	static String text(Duration d) {
		long seconds = d.getSeconds();
		if (0 == seconds % 86_400)
			return (seconds / 86_400) + "d";
		if (0 == seconds % 3_600)
			return (seconds / 3_600) + "h";
		if (0 == seconds % 60)
			return (seconds / 60) + "m";
		return seconds + "s";
	}

	private static Duration duration(Config config, String key, String at, Duration otherwise, Duration min, Duration max,
			String range, List<String> reasons) {
		if (!config.hasPath(key))
			return otherwise;
		try {
			Duration value = config.getDuration(key);
			if (value.compareTo(min) < 0 || value.compareTo(max) > 0)
			{
				reasons.add(at + key + " must be " + range + ", not " + config.getValue(key).unwrapped());
				return otherwise;
			}
			return value;
		} catch (ConfigException e) {
			reasons.add(at + key + " must be a duration, e.g. 24h");
			return otherwise;
		}
	}

	private static int number(Config c, String key, String at, int otherwise, int min, int max, List<String> reasons) {
		if (!c.hasPath(key))
			return otherwise;
		try {
			int value = c.getInt(key);
			if (value < min || value > max)
				reasons.add(at + ": " + key + " must be " + min + ".." + max + ", not " + value);
			return value;
		} catch (ConfigException e) {
			reasons.add(at + ": " + key + " must be a number");
			return otherwise;
		}
	}

	/** A list of distinct strings (a single string is a list of one), at most {@code max}, each matching {@code shape}. */
	private static List<String> strings(Config c, String key, String at, int max, Pattern shape, List<String> reasons) {
		if (!c.hasPath(key))
			return List.of();
		ConfigValue value = c.getValue(key);
		List<String> out = new ArrayList<>();
		if (value.valueType() == ConfigValueType.STRING)
			out.add(value.unwrapped().toString().strip());
		else if (value.valueType() == ConfigValueType.LIST)
		{
			for (ConfigValue item : c.getList(key))
			{
				if (item.valueType() != ConfigValueType.STRING)
				{
					reasons.add(at + key + " must be a list of strings (quote an address)");
					return List.of();
				}
				out.add(item.unwrapped().toString().strip());
			}
		}
		else
		{
			reasons.add(at + key + " must be a list of strings");
			return List.of();
		}
		if (out.size() > max)
			reasons.add(at + key + " names more than " + max);
		if (null != shape)
			for (String item : out)
				if (!shape.matcher(item).matches())
					reasons.add(at + key + ": '" + item + "' is not a name");
		return new ArrayList<>(new LinkedHashSet<>(out));
	}
}
