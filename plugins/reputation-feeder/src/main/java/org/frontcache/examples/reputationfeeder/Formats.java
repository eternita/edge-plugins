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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads a feed's body into address blocks, and judges the result. Everything that is not a good answer is a
 * {@link Refused} - and the caller then keeps what the feed last gave.
 *
 * <p>Every parser is strict: <b>one entry that is not an address or a CIDR block refuses the whole result</b>. An error
 * page served with status 200 fails there, and so does a file in a shape the publisher changed.
 */
final class Formats {

	/** The body was fetched, and is not something to put on a list. */
	static final class Refused extends IOException {
		private static final long serialVersionUID = 1L;

		Refused(String message) {
			super(message);
		}
	}

	/**
	 * What a body held.
	 *
	 * @param blocks  each block once, in the file's order, after the feed's filters
	 * @param labels  what the file says of a block, where it says anything - a listing's id, a region and service, a
	 *                tag; for {@code reputation-feeder-lookup}, never written to a list
	 * @param token   the publisher's own version of the file (a sync token, a timestamp), or null
	 * @param notices lines the publisher asks to keep with the data - a copyright and its date
	 */
	record Parsed(List<Block> blocks, Map<Block, String> labels, String token, List<String> notices) {
	}

	/** The blocks of one result as they are read: each once, the first label kept, equal labels one string. */
	private static final class Taken {
		private final Map<Block, String> blocks = new LinkedHashMap<>();
		private final Map<String, String> strings = new HashMap<>();

		void add(Block block, String label) {
			String l = (null == label || label.isBlank()) ? null : ReputationFeederPlugin.plain(label, 80);
			blocks.putIfAbsent(block, (null == l) ? null : strings.computeIfAbsent(l, x -> x));
		}

		/** Each block without the addresses of {@code except}; what is left of a block keeps its label. */
		Taken minus(List<Block> except) {
			if (except.isEmpty())
				return this;
			Taken left = new Taken();
			blocks.forEach((block, label) -> {
				for (Block piece : block.minusAll(except))
					left.add(piece, label);
			});
			return left;
		}

		Parsed parsed(String token, List<String> notices) {
			Map<Block, String> labels = new HashMap<>();
			blocks.forEach((block, label) -> {
				if (null != label)
					labels.put(block, label);
			});
			return new Parsed(new ArrayList<>(blocks.keySet()), labels, token, notices);
		}
	}

	private Formats() {
	}

	static Parsed parse(FeederConfig.Feed feed, byte[] body) throws Refused {
		String text = new String(body, StandardCharsets.UTF_8);
		Parsed parsed = switch (feed.format()) {
			case TEXT -> text(text);
			case PREFIXES -> prefixes(text, feed.scopes());
			case AWS -> aws(text, feed.include(), feed.except(), feed.regions());
			case SPAMHAUS -> spamhaus(text);
			case AZURE -> azure(text, feed.include(), feed.except());
		};
		check(parsed.blocks(), feed);
		return parsed;
	}

	/**
	 * What every result must pass, whatever its format: a count within the feed's bounds, no block wider than a list
	 * may hold, none in space no published list names.
	 */
	static void check(List<Block> blocks, FeederConfig.Feed feed) throws Refused {
		if (blocks.size() < feed.minEntries())
			throw new Refused("the answer holds " + blocks.size() + " address block(s) - under min-entries "
					+ feed.minEntries() + (blocks.isEmpty() ? " (an empty list is never taken)" : ""));
		if (blocks.size() > feed.maxEntries())
			throw new Refused("the answer holds " + blocks.size() + " address blocks - over max-entries "
					+ feed.maxEntries());
		for (Block block : blocks)
		{
			if (block.tooWide())
				throw new Refused(block.text() + " is wider than a list may hold (/" + (block.isV6() ? Block.WIDEST_V6
						: Block.WIDEST_V4) + ")");
			if (block.overlapsAny(Block.RESERVED))
				throw new Refused(block.text() + " is private, loopback, link-local or multicast space - no feed lists that");
		}
	}

	// ---- text: one address or block per line --------------------------------------------------------------------

	static Parsed text(String text) throws Refused {
		Taken taken = new Taken();
		int number = 0;
		for (String line : text.split("\n", -1))
		{
			number++;
			String entry = line;
			String label = null;
			int comment = firstOf(entry, '#', ';');
			if (-1 < comment)
			{
				label = entry.substring(comment + 1).strip();   // "1.10.16.0/20 ; SBL256894"
				entry = entry.substring(0, comment);
			}
			entry = entry.strip();
			if (entry.isEmpty())
				continue;
			Block block = Block.parse(entry);
			if (null == block)
				throw new Refused("line " + number + " is not an address or a CIDR block");
			taken.add(block, label);
		}
		return taken.parsed(null, List.of());
	}

	private static int firstOf(String s, char a, char b) {
		int i = s.indexOf(a);
		int j = s.indexOf(b);
		return (0 > i) ? j : (0 > j) ? i : Math.min(i, j);
	}

	// ---- prefixes: {"prefixes":[{"ipv4Prefix":"..."},{"ipv6Prefix":"..."}]} ----------------------------------------

	static Parsed prefixes(String json, List<String> scopes) throws Refused {
		Map<?, ?> root = object(json);
		if (!(root.get("prefixes") instanceof List<?> entries))
			throw new Refused("the answer has no \"prefixes\" list");
		Taken taken = new Taken();
		Set<String> seen = new LinkedHashSet<>();
		for (Object entry : entries)
		{
			if (!(entry instanceof Map<?, ?> e))
				throw new Refused("a \"prefixes\" entry is not an object");
			Object prefix = (null != e.get("ipv4Prefix")) ? e.get("ipv4Prefix") : e.get("ipv6Prefix");
			Block block = (prefix instanceof String s) ? Block.parse(s) : null;
			if (null == block)
				throw new Refused("a \"prefixes\" entry has no ipv4Prefix or ipv6Prefix that is a CIDR block");
			String scope = string(e.get("scope"));
			seen.add(scope);
			if (!scopes.isEmpty() && !scopes.contains(scope))
				continue;
			taken.add(block, scope);
		}
		named(scopes, seen, "scope");
		return taken.parsed(string(root.get("syncToken")), List.of());
	}

	// ---- aws: ip-ranges.json ----------------------------------------------------------------------------------------

	static Parsed aws(String json, List<String> services, List<String> except, List<String> regions) throws Refused {
		Map<?, ?> root = object(json);
		if (!(root.get("prefixes") instanceof List<?> v4))
			throw new Refused("the answer has no \"prefixes\" list");
		// ipv6_prefixes may be absent: a mirror that keeps IPv4 only is still that file
		List<?> v6 = (root.get("ipv6_prefixes") instanceof List<?> list) ? list : List.of();

		Taken taken = new Taken();
		List<Block> excepted = new ArrayList<>();
		Set<String> seenServices = new LinkedHashSet<>();
		Set<String> seenRegions = new LinkedHashSet<>();
		for (int family = 0; family < 2; family++)
		{
			String key = (0 == family) ? "ip_prefix" : "ipv6_prefix";
			for (Object entry : (0 == family) ? v4 : v6)
			{
				if (!(entry instanceof Map<?, ?> e))
					throw new Refused("an entry of the ranges is not an object");
				Block block = (e.get(key) instanceof String s) ? Block.parse(s) : null;
				if (null == block)
					throw new Refused("an entry of the ranges has no " + key + " that is a CIDR block");
				String service = string(e.get("service"));
				String region = string(e.get("region"));
				seenServices.add(service);
				seenRegions.add(region);
				// excepted in every region: a health checker is not listed because it checks from elsewhere
				if (except.contains(service))
					excepted.add(block);
				else if (services.contains(service) && (regions.isEmpty() || regions.contains(region)))
					taken.add(block, region + " " + service);
			}
		}
		named(services, seenServices, "service");
		// an excepted service the file no longer has would put its addresses ON the list - the one way a renamed
		// name restricts more instead of less
		named(except, seenServices, "service");
		named(regions, seenRegions, "region");
		// cut out exactly: AWS announces whole /11s for EC2 with a health checker's /26 inside - leaving such a block
		// out whole lost over a fifth of EC2's addresses (measured on the file of 2026-12-15)
		return taken.minus(excepted).parsed(string(root.get("syncToken")), List.of());
	}

	// ---- azure: ServiceTags_Public_<date>.json -------------------------------------------------------------------------

	static Parsed azure(String json, List<String> tags, List<String> except) throws Refused {
		Map<?, ?> root = object(json);
		if (!(root.get("values") instanceof List<?> values))
			throw new Refused("the answer has no \"values\" list");
		Taken taken = new Taken();
		List<Block> excepted = new ArrayList<>();
		Set<String> seen = new LinkedHashSet<>();
		for (Object value : values)
		{
			if (!(value instanceof Map<?, ?> v) || !(v.get("name") instanceof String name))
				throw new Refused("an entry of \"values\" has no name");
			seen.add(name);
			boolean excepts = except.contains(name);
			if (!excepts && !tags.contains(name))
				continue;   // the file holds some hundred thousand prefixes of tags nobody asked for: not read
			if (!(v.get("properties") instanceof Map<?, ?> properties)
					|| !(properties.get("addressPrefixes") instanceof List<?> prefixes))
				throw new Refused("the tag '" + name + "' has no addressPrefixes list");
			for (Object prefix : prefixes)
			{
				Block block = (prefix instanceof String s) ? Block.parse(s) : null;
				if (null == block)
					throw new Refused("the tag '" + name + "' has an address prefix that is not a CIDR block");
				if (excepts)
					excepted.add(block);
				else
					taken.add(block, name);
			}
		}
		named(tags, seen, "tag");
		named(except, seen, "tag");
		return taken.minus(excepted).parsed(string(root.get("changeNumber")), List.of());
	}

	/** The file's own address on Microsoft's download host - and nothing else a page may link to. */
	private static final java.util.regex.Pattern AZURE_FILE = java.util.regex.Pattern.compile(
			"https://download\\.microsoft\\.com/download/[0-9A-Za-z/_-]{1,200}/ServiceTags_Public_(\\d{8})\\.json");

	/**
	 * The newest service tags file Microsoft's download page links to. The page is somebody else's HTML: only a link
	 * of exactly this shape, on this host, is ever taken from it.
	 */
	static java.net.URI azureFile(byte[] page) throws Refused {
		java.util.regex.Matcher link = AZURE_FILE.matcher(new String(page, StandardCharsets.ISO_8859_1));
		String newest = null;
		String date = "";
		while (link.find())
			if (link.group(1).compareTo(date) > 0)
			{
				date = link.group(1);
				newest = link.group();
			}
		if (null == newest)
			throw new Refused("no ServiceTags_Public link on the page - its layout changed; a mirror of the file works"
					+ " with url = <mirror> (see the README)");
		return java.net.URI.create(newest);
	}

	/** {@code ServiceTags_Public_20261207.json} of the file's address. */
	static String fileName(java.net.URI file) {
		String path = file.getPath();
		return path.substring(path.lastIndexOf('/') + 1);
	}

	/** A filter value the file does not have is most often a renamed one - and a list quietly short of it. */
	private static void named(List<String> asked, Set<String> seen, String what) throws Refused {
		for (String name : asked)
			if (!seen.contains(name))
				throw new Refused("the answer has no " + what + " '" + name + "' - renamed, or misspelt in the config");
	}

	// ---- spamhaus: one JSON object per line, the last the metadata record --------------------------------------------

	static Parsed spamhaus(String ndjson) throws Refused {
		Taken taken = new Taken();
		int entries = 0;
		Map<?, ?> metadata = null;
		int number = 0;
		for (String line : ndjson.split("\n", -1))
		{
			number++;
			if (line.isBlank())
				continue;
			if (null != metadata)
				throw new Refused("line " + number + " follows the metadata record - it is the file's last line");
			Map<?, ?> record;
			try {
				record = (Json.parse(line.strip()) instanceof Map<?, ?> map) ? map : null;
			} catch (IllegalArgumentException e) {
				record = null;
			}
			if (null == record)
				throw new Refused("line " + number + " is not a JSON object");
			if (null != record.get("type"))
			{
				if (!"metadata".equals(record.get("type")))
					throw new Refused("line " + number + " is a record of a type this plugin does not know");
				metadata = record;
				continue;
			}
			Block block = (record.get("cidr") instanceof String s) ? Block.parse(s) : null;
			if (null == block)
				throw new Refused("line " + number + " has no cidr that is a CIDR block");
			entries++;
			taken.add(block, (record.get("sblid") instanceof String id) ? id : null);
		}
		// a file cut short is otherwise a valid, shorter list
		if (null == metadata)
			throw new Refused("the answer has no metadata record - it is cut short, or not a DROP list");
		if (!(metadata.get("records") instanceof Double records) || records.longValue() != entries)
			throw new Refused("the metadata record counts " + number(metadata.get("records")) + " records, the answer holds "
					+ entries);

		String timestamp = number(metadata.get("timestamp"));
		List<String> notices = new ArrayList<>();
		// their terms: the date and the copyright text stay with the data
		StringBuilder notice = new StringBuilder();
		if (metadata.get("copyright") instanceof String copyright)
			notice.append(copyright);
		if (metadata.get("timestamp") instanceof Double seconds)
			notice.append(notice.isEmpty() ? "" : " - ").append(Instant.ofEpochSecond(seconds.longValue()));
		if (metadata.get("terms") instanceof String terms)
			notice.append(notice.isEmpty() ? "" : " - ").append(terms);
		if (!notice.isEmpty())
			notices.add(notice.toString());
		return taken.parsed(timestamp, notices);
	}

	// ---- JSON --------------------------------------------------------------------------------------------------------

	private static Map<?, ?> object(String json) throws Refused {
		Object root;
		try {
			root = Json.parse(json);
		} catch (IllegalArgumentException e) {
			throw new Refused("the answer is " + e.getMessage());
		}
		if (!(root instanceof Map<?, ?> map))
			throw new Refused("the answer is not a JSON object");
		return map;
	}

	/** A string as it is, a whole number without its fraction; null for anything else. */
	private static String string(Object value) {
		return (value instanceof String s) ? s : (value instanceof Double) ? number(value) : null;
	}

	private static String number(Object value) {
		if (value instanceof Double d && d == Math.rint(d) && Math.abs(d) < 1e15)
			return String.valueOf(d.longValue());
		return (null == value) ? "no" : String.valueOf(value);
	}
}
