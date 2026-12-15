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

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * One address block of a list: an address or a CIDR block, its host bits cleared. Two blocks are equal when they are
 * the same network, however each was spelt.
 *
 * <p>Parsing never looks a name up: only text that is an IP literal by its characters reaches the JDK's parser.
 */
final class Block {

	/** Four decimal parts without a leading zero - {@code 010.1.1.1} is octal to some parsers and ten to others. */
	private static final Pattern IPV4 = Pattern.compile("(?:0|[1-9]\\d{0,2})(?:\\.(?:0|[1-9]\\d{0,2})){3}");
	/** Hex groups and colons, an IPv4 tail allowed; no zone id, no brackets. */
	private static final Pattern IPV6 = Pattern.compile("[0-9a-fA-F:]{2,39}(?:\\.[0-9.]{1,14})?");
	private static final Pattern PREFIX = Pattern.compile("\\d{1,3}");

	/**
	 * Space no published list of other people's addresses holds: this host, private networks, shared and link-local
	 * space, multicast. A feed naming any of it names the node's own load balancer or its health checks.
	 */
	static final List<Block> RESERVED = List.of(parse("0.0.0.0/8"), parse("10.0.0.0/8"), parse("100.64.0.0/10"),
			parse("127.0.0.0/8"), parse("169.254.0.0/16"), parse("172.16.0.0/12"), parse("192.168.0.0/16"),
			parse("224.0.0.0/4"), parse("::/127"), parse("fc00::/7"), parse("fe80::/10"), parse("ff00::/8"));

	/** The widest block a list may hold, by family: nothing wider than an IPv4 /8 or an IPv6 /16. */
	static final int WIDEST_V4 = 8;
	static final int WIDEST_V6 = 16;

	private final boolean v6;
	private final long high;
	private final long low;
	private final int prefix;
	private final String text;

	private Block(boolean v6, long high, long low, int prefix, String text) {
		this.v6 = v6;
		this.high = high;
		this.low = low;
		this.prefix = prefix;
		this.text = text;
	}

	/** @return the block, or null when the text is not an address or address/prefix */
	static Block parse(String text) {
		if (null == text)
			return null;
		String t = text.strip();
		int slash = t.indexOf('/');
		String address = (0 > slash) ? t : t.substring(0, slash);
		boolean colon = -1 < address.indexOf(':');
		if (!(colon ? IPV6 : IPV4).matcher(address).matches())
			return null;
		InetAddress parsed;
		try {
			parsed = InetAddress.ofLiteral(address);
		} catch (IllegalArgumentException e) {
			return null;
		}
		boolean v6 = !(parsed instanceof Inet4Address);   // an IPv4-mapped literal is the IPv4 address, as the node reads it
		int bits = v6 ? 128 : 32;
		int prefix = bits;
		if (-1 < slash)
		{
			String p = t.substring(slash + 1);
			if (!PREFIX.matcher(p).matches())
				return null;
			prefix = Integer.parseInt(p);
			if (prefix > bits)
				return null;
		}
		byte[] bytes = parsed.getAddress();
		long high = 0;
		long low = 0;
		if (v6)
		{
			for (int i = 0; i < 8; i++)
				high = (high << 8) | (bytes[i] & 0xFFL);
			for (int i = 8; i < 16; i++)
				low = (low << 8) | (bytes[i] & 0xFFL);
		}
		else
			for (int i = 0; i < 4; i++)
				low = (low << 8) | (bytes[i] & 0xFFL);
		long maskedHigh = v6 ? high & mask64(prefix) : 0;
		long maskedLow = v6 ? low & mask64(prefix - 64) : low & (mask64(prefix + 32) & 0xFFFFFFFFL);
		boolean aligned = maskedHigh == high && maskedLow == low;
		// the source's own spelling when it names the network (a compressed IPv6 stays compressed), else the JDK's
		String network = (aligned && colon == v6) ? address.toLowerCase(java.util.Locale.ROOT)
				: spell(v6, maskedHigh, maskedLow);
		return new Block(v6, maskedHigh, maskedLow, prefix, (prefix == bits) ? network : network + "/" + prefix);
	}

	/** The network as text: dotted for IPv4, and for IPv6 lower case with its longest run of zero groups as {@code ::}. */
	private static String spell(boolean v6, long high, long low) {
		if (!v6)
			return ((low >>> 24) & 0xff) + "." + ((low >>> 16) & 0xff) + "." + ((low >>> 8) & 0xff) + "." + (low & 0xff);
		int[] groups = new int[8];
		for (int i = 0; i < 4; i++)
		{
			groups[i] = (int) ((high >>> (48 - 16 * i)) & 0xffff);
			groups[4 + i] = (int) ((low >>> (48 - 16 * i)) & 0xffff);
		}
		int runStart = -1;
		int runLength = 1;   // a single zero group is written out
		for (int i = 0; i < 8; i++)
		{
			int j = i;
			while (j < 8 && 0 == groups[j])
				j++;
			if (j - i > runLength)
			{
				runStart = i;
				runLength = j - i;
			}
			i = Math.max(i, j);
		}
		StringBuilder out = new StringBuilder();
		for (int i = 0; i < 8; i++)
		{
			if (i == runStart)
			{
				out.append("::");
				i += runLength - 1;
				continue;
			}
			if (0 < out.length() && ':' != out.charAt(out.length() - 1))
				out.append(':');
			out.append(Integer.toHexString(groups[i]));
		}
		return out.toString();
	}

	/** The top {@code bits} of 64 set; none for 0 or less, all for 64 or more. */
	private static long mask64(int bits) {
		if (bits <= 0)
			return 0L;
		if (bits >= 64)
			return -1L;
		return -1L << (64 - bits);
	}

	boolean isV6() {
		return v6;
	}

	int prefix() {
		return prefix;
	}

	/** The line a list holds for it. */
	String text() {
		return text;
	}

	/** Whether every address of {@code other} is in this block. */
	boolean contains(Block other) {
		if (v6 != other.v6 || prefix > other.prefix)
			return false;
		Block masked = other.widenedTo(prefix);
		return masked.high == high && masked.low == low;
	}

	/** Whether the two share an address - with CIDR blocks, whether one contains the other. */
	boolean overlaps(Block other) {
		return contains(other) || other.contains(this);
	}

	/** The block of {@code bits} this one lies in; {@code bits} is at most its own prefix. */
	private Block widenedTo(int bits) {
		if (bits == prefix)
			return this;
		long h = v6 ? high & mask64(bits) : 0;
		long l = v6 ? low & mask64(bits - 64) : low & (mask64(bits + 32) & 0xFFFFFFFFL);
		return new Block(v6, h, l, bits, null);
	}

	/** The other half of the block one bit wider that holds this one. */
	private Block sibling() {
		long h = high;
		long l = low;
		if (!v6)
			l ^= 1L << (32 - prefix);
		else if (prefix <= 64)
			h ^= 1L << (64 - prefix);
		else
			l ^= 1L << (128 - prefix);
		String network = spell(v6, h, l);
		return new Block(v6, h, l, prefix, (prefix == (v6 ? 128 : 32)) ? network : network + "/" + prefix);
	}

	/**
	 * This block without the addresses of {@code other}, as blocks: itself when they share none, nothing when
	 * {@code other} holds it all, and else one block per bit between the two prefix lengths - exactly the addresses
	 * left, none more and none fewer.
	 */
	List<Block> minus(Block other) {
		if (!overlaps(other))
			return List.of(this);
		if (other.contains(this))
			return List.of();
		List<Block> left = new ArrayList<>(other.prefix - prefix);
		for (int bits = prefix + 1; bits <= other.prefix; bits++)
			left.add(other.widenedTo(bits).sibling());   // at each width, the half that does not hold other
		return left;
	}

	/** The block without the addresses of any of {@code others}, as blocks. */
	List<Block> minusAll(Collection<Block> others) {
		List<Block> pieces = List.of(this);
		for (Block other : others)
		{
			boolean touched = false;
			for (Block piece : pieces)
				if (piece.overlaps(other))
				{
					touched = true;
					break;
				}
			if (!touched)
				continue;
			List<Block> next = new ArrayList<>();
			for (Block piece : pieces)
				next.addAll(piece.minus(other));
			pieces = next;
		}
		return pieces;
	}

	/** Whether the block is wider than a list may hold. */
	boolean tooWide() {
		return prefix < (v6 ? WIDEST_V6 : WIDEST_V4);
	}

	/** Whether the block shares an address with any of {@code others}. */
	boolean overlapsAny(Collection<Block> others) {
		for (Block other : others)
			if (overlaps(other))
				return true;
		return false;
	}

	/**
	 * The blocks of a list once each is there only once and none lies inside another: what is left covers exactly the
	 * same addresses. Siblings are not merged into a wider block - the list stays comparable with its sources.
	 *
	 * @return the blocks to keep, as a set
	 */
	static Set<Block> collapse(Collection<Block> blocks) {
		List<Block> widestFirst = new ArrayList<>(new HashSet<>(blocks));
		widestFirst.sort(Comparator.comparingInt(Block::prefix));
		// family -> prefix length -> the networks kept at that length
		Map<Boolean, Map<Integer, Set<Block>>> kept = new HashMap<>();
		Set<Block> out = new HashSet<>();
		for (Block block : widestFirst)
		{
			Map<Integer, Set<Block>> family = kept.computeIfAbsent(block.v6, f -> new HashMap<>());
			boolean covered = false;
			for (Map.Entry<Integer, Set<Block>> level : family.entrySet())
				if (level.getKey() < block.prefix && level.getValue().contains(block.widenedTo(level.getKey())))
				{
					covered = true;
					break;
				}
			if (covered)
				continue;
			family.computeIfAbsent(block.prefix, p -> new HashSet<>()).add(block);
			out.add(block);
		}
		return out;
	}

	@Override
	public boolean equals(Object o) {
		return o instanceof Block b && v6 == b.v6 && prefix == b.prefix && high == b.high && low == b.low;
	}

	@Override
	public int hashCode() {
		return Long.hashCode(high) * 31 + Long.hashCode(low) * 17 + prefix + (v6 ? 7 : 0);
	}

	@Override
	public String toString() {
		return text;
	}
}
