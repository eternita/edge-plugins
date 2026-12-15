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
	 * @param token   the publisher's own version of the file (a sync token, a timestamp), or null
	 * @param notices lines the publisher asks to keep with the data - a copyright and its date
	 */
	record Parsed(List<Block> blocks, String token, List<String> notices) {
	}

	private Formats() {
	}

	static Parsed parse(FeederConfig.Feed feed, byte[] body) throws Refused {
		String text = new String(body, StandardCharsets.UTF_8);
		Parsed parsed = switch (feed.format()) {
			case TEXT -> text(text);
			case PREFIXES -> prefixes(text, feed.scopes());
			case AWS -> aws(text, feed.services(), feed.exceptServices(), feed.regions());
			case SPAMHAUS -> spamhaus(text);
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
		Set<Block> blocks = new LinkedHashSet<>();
		int number = 0;
		for (String line : text.split("\n", -1))
		{
			number++;
			String entry = line;
			int comment = firstOf(entry, '#', ';');
			if (-1 < comment)
				entry = entry.substring(0, comment);
			entry = entry.strip();
			if (entry.isEmpty())
				continue;
			Block block = Block.parse(entry);
			if (null == block)
				throw new Refused("line " + number + " is not an address or a CIDR block");
			blocks.add(block);
		}
		return new Parsed(new ArrayList<>(blocks), null, List.of());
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
		Set<Block> blocks = new LinkedHashSet<>();
		Set<String> seen = new LinkedHashSet<>();
		for (Object entry : entries)
		{
			if (!(entry instanceof Map<?, ?> e))
				throw new Refused("a \"prefixes\" entry is not an object");
			Object prefix = (null != e.get("ipv4Prefix")) ? e.get("ipv4Prefix") : e.get("ipv6Prefix");
			Block block = (prefix instanceof String s) ? Block.parse(s) : null;
			if (null == block)
				throw new Refused("a \"prefixes\" entry has no ipv4Prefix or ipv6Prefix that is a CIDR block");
			if (!scopes.isEmpty())
			{
				String scope = string(e.get("scope"));
				seen.add(scope);
				if (!scopes.contains(scope))
					continue;
			}
			blocks.add(block);
		}
		named(scopes, seen, "scope");
		return new Parsed(new ArrayList<>(blocks), string(root.get("syncToken")), List.of());
	}

	// ---- aws: ip-ranges.json ----------------------------------------------------------------------------------------

	static Parsed aws(String json, List<String> services, List<String> except, List<String> regions) throws Refused {
		Map<?, ?> root = object(json);
		if (!(root.get("prefixes") instanceof List<?> v4))
			throw new Refused("the answer has no \"prefixes\" list");
		// ipv6_prefixes may be absent: a mirror that keeps IPv4 only is still that file
		List<?> v6 = (root.get("ipv6_prefixes") instanceof List<?> list) ? list : List.of();

		Set<Block> taken = new LinkedHashSet<>();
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
					taken.add(block);
			}
		}
		named(services, seenServices, "service");
		named(regions, seenRegions, "region");
		// cut out exactly: AWS announces whole /11s for EC2 with a health checker's /26 inside - leaving such a block
		// out whole lost over a fifth of EC2's addresses (measured on the file of 2026-12-15)
		Set<Block> blocks = new LinkedHashSet<>();
		for (Block block : taken)
			blocks.addAll(block.minusAll(excepted));
		return new Parsed(new ArrayList<>(blocks), string(root.get("syncToken")), List.of());
	}

	/** A filter value the file does not have is most often a renamed one - and a list quietly short of it. */
	private static void named(List<String> asked, Set<String> seen, String what) throws Refused {
		for (String name : asked)
			if (!seen.contains(name))
				throw new Refused("the answer has no " + what + " '" + name + "' - renamed, or misspelt in the config");
	}

	// ---- spamhaus: one JSON object per line, the last the metadata record --------------------------------------------

	static Parsed spamhaus(String ndjson) throws Refused {
		Set<Block> blocks = new LinkedHashSet<>();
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
			blocks.add(block);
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
		return new Parsed(new ArrayList<>(blocks), timestamp, notices);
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
