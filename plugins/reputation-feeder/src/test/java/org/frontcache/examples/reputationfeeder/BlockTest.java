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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.frontcache.plugin.testkit.ManagedLists;
import org.junit.Test;

public class BlockTest {

	private static Block b(String text) {
		Block block = Block.parse(text);
		assertNotNull(text + " should parse", block);
		return block;
	}

	@Test
	public void anAddressOrABlockParsesAndKeepsTheSourcesSpelling() {
		assertEquals("198.51.100.7", b("198.51.100.7").text());
		assertEquals("198.51.100.0/24", b(" 198.51.100.0/24 ").text());
		assertEquals("2a00:4c80::/29", b("2A00:4C80::/29").text());
		assertEquals("2001:db8::1", b("2001:db8::1").text());
		assertEquals(32, b("198.51.100.7").prefix());
		assertEquals(128, b("2001:db8::1").prefix());
		assertFalse(b("198.51.100.0/24").isV6());
		assertTrue(b("2001:db8::/32").isV6());
	}

	@Test
	public void hostBitsAreClearedSoTwoSpellingsOfOneNetworkAreEqual() {
		assertEquals(b("198.51.100.0/24"), b("198.51.100.77/24"));
		assertEquals("198.51.100.0/24", b("198.51.100.77/24").text());
		assertEquals(b("2001:db8::/32"), b("2001:db8:ffff::1/32"));
		assertEquals("a network the plugin spells itself is compressed", "2001:db8::/32", b("2001:db8:ffff::1/32").text());
		assertEquals("2001:0:0:1::/64", b("2001:0:0:1::5/64").text());
		assertEquals("::/8", b("0:0:0:0:0:0:0:1/8").text());
		assertEquals(b("198.51.100.7"), b("198.51.100.7/32"));
		assertEquals(b("198.51.100.0/24").hashCode(), b("198.51.100.77/24").hashCode());
		// an IPv4-mapped literal is the IPv4 address, as the node reads it
		assertEquals(b("198.51.100.7"), b("::ffff:198.51.100.7"));
		assertFalse(b("::ffff:198.51.100.7").isV6());
	}

	@Test
	public void whatIsNotAnAddressIsRefusedAndNeverLookedUp() {
		for (String bad : List.of("", " ", "example.com", "evil.example.com/24", "localhost", "198.51.100", "198.51.100.7.1",
				"198.51.100.256", "010.1.1.1", "198.51.100.0/33", "198.51.100.0/", "198.51.100.0/-1", "198.51.100.0/2 4",
				"2001:db8::/129", "fe80::1%eth0", "[2001:db8::1]", "2001:db8::g", "198.51.100.0/24\n10.0.0.0/8",
				"198.51.100.0/24 # x", "0x7f.1", "1", "::ffff:198.51.100.7/120"))
			assertNull("'" + bad + "' is not a block", Block.parse(bad));
		assertNull(Block.parse(null));
	}

	@Test
	public void everySpellingIsOneTheNodesListAccepts() {
		for (String text : List.of("198.51.100.7", "198.51.100.77/24", "2A00:4C80::/29", "2001:db8:ffff::1/32", "::ffff:198.51.100.7",
				"2001:db8::1", "3.0.0.0/9", "2001:db8:1:2:3:4:5:6/127"))
			assertTrue(b(text).text() + " (from " + text + ")", ManagedLists.isBlock(b(text).text()));
	}

	@Test
	public void containsAndOverlaps() {
		assertTrue(b("198.51.100.0/24").contains(b("198.51.100.7")));
		assertTrue(b("198.51.100.0/24").contains(b("198.51.100.128/25")));
		assertTrue(b("198.51.100.0/24").contains(b("198.51.100.0/24")));
		assertFalse(b("198.51.100.128/25").contains(b("198.51.100.0/24")));
		assertFalse(b("198.51.100.0/24").contains(b("198.51.101.7")));
		assertTrue(b("198.51.100.128/25").overlaps(b("198.51.100.0/24")));
		assertFalse(b("198.51.100.0/25").overlaps(b("198.51.100.128/25")));
		assertTrue(b("2001:db8::/32").contains(b("2001:db8:40::/48")));
		assertTrue(b("2001:db8:40::/48").overlaps(b("2001:db8::/32")));
		assertTrue(b("2001:db8::/64").contains(b("2001:db8::ffff:ffff:ffff:ffff")));
		assertFalse(b("2001:db8::/64").contains(b("2001:db8:0:1::1")));
		// never across families
		assertFalse(b("0.0.0.0/0").contains(b("::1")));
		assertFalse(b("::/0").contains(b("198.51.100.7")));
		assertTrue(b("0.0.0.0/0").contains(b("255.255.255.255")));
		assertTrue(b("::/0").contains(b("ffff::1")));
	}

	private static List<String> texts(List<Block> blocks) {
		return blocks.stream().map(Block::text).toList();
	}

	@Test
	public void minusCutsOutExactlyTheOtherBlocksAddresses() {
		// nothing shared: itself; all of it held: nothing
		assertEquals(List.of("198.51.100.0/24"), texts(b("198.51.100.0/24").minus(b("203.0.113.0/24"))));
		assertEquals(List.of(), texts(b("198.51.100.0/24").minus(b("198.51.100.0/24"))));
		assertEquals(List.of(), texts(b("198.51.100.64/26").minus(b("198.51.100.0/24"))));
		// one block per bit between the two prefix lengths
		assertEquals(List.of("198.51.100.128/25", "198.51.100.0/26"), texts(b("198.51.100.0/24").minus(b("198.51.100.64/26"))));
		assertEquals(List.of("198.51.100.0/25", "198.51.100.192/26", "198.51.100.160/27", "198.51.100.144/28",
				"198.51.100.136/29", "198.51.100.132/30", "198.51.100.130/31", "198.51.100.129"),
				texts(b("198.51.100.0/24").minus(b("198.51.100.128"))));
		assertEquals(List.of("2001:db8:8000::/33", "2001:db8:4000::/34", "2001:db8:2000::/35", "2001:db8:1000::/36"),
				texts(b("2001:db8::/32").minus(b("2001:db8::/36"))));
		// across the two halves of an IPv6 address
		List<Block> left = b("2001:db8::/63").minus(b("2001:db8:0:1:8000::/65"));
		assertEquals(List.of("2001:db8::/64", "2001:db8:0:1::/65"), texts(left));

		// what is left and what was cut out are the block, and share nothing
		Block whole = b("44.224.0.0/11");
		Block hole = b("44.234.90.252/30");
		List<Block> rest = whole.minus(hole);
		assertEquals(19, rest.size());
		long addresses = 4;
		for (Block piece : rest)
		{
			assertTrue(whole.contains(piece));
			assertFalse(piece.overlaps(hole));
			for (Block other : rest)
				assertTrue(piece == other || !piece.overlaps(other));
			addresses += 1L << (32 - piece.prefix());
		}
		assertEquals(1L << 21, addresses);
	}

	@Test
	public void minusAllCutsOutEveryOne() {
		assertEquals(List.of("198.51.100.0/24"), texts(b("198.51.100.0/24").minusAll(List.of(b("203.0.113.0/24"), b("2001:db8::/32")))));
		assertEquals(List.of("198.51.100.192/26", "198.51.100.0/26"),
				texts(b("198.51.100.0/24").minusAll(List.of(b("198.51.100.64/26"), b("198.51.100.128/26")))));
		assertEquals(List.of(), texts(b("198.51.100.0/24").minusAll(List.of(b("198.51.100.0/25"), b("198.51.100.128/25")))));
		assertEquals(List.of(), texts(b("198.51.100.0/24").minusAll(List.of(b("203.0.113.0/24"), b("198.0.0.0/8")))));
	}

	@Test
	public void whatIsTooWideOrInSpaceNoListNames() {
		assertTrue(b("0.0.0.0/0").tooWide());
		assertTrue(b("64.0.0.0/7").tooWide());
		assertFalse(b("3.0.0.0/8").tooWide());
		assertTrue(b("::/0").tooWide());
		assertTrue(b("2000::/15").tooWide());
		assertFalse(b("2a00::/16").tooWide());

		for (String reserved : List.of("10.1.2.3", "10.0.0.0/8", "8.0.0.0/5", "127.0.0.1", "169.254.169.254", "172.20.0.0/16",
				"192.168.1.0/24", "100.64.0.1", "224.0.0.251", "0.0.0.0", "::1", "::", "fd00::1", "fe80::1", "ff02::1",
				"fc00::/6"))
			assertTrue(reserved + " is space no feed lists", b(reserved).overlapsAny(Block.RESERVED));
		for (String fine : List.of("198.51.100.0/24", "3.0.0.0/9", "100.63.255.255", "100.128.0.0/9", "172.32.0.0/16", "11.0.0.0/8",
				"2001:db8::/32", "2a00:4c80::/29", "::2"))
			assertFalse(fine + " is ordinary space", b(fine).overlapsAny(Block.RESERVED));
	}

	@Test
	public void collapseDropsWhatAnotherBlockHoldsAndMergesNothing() {
		List<Block> blocks = new ArrayList<>(List.of(b("198.51.100.0/24"), b("198.51.100.7"), b("198.51.100.128/25"),
				b("198.51.100.0/24"), b("203.0.113.0/25"), b("203.0.113.128/25"), b("2001:db8::/32"), b("2001:db8:40::/48"),
				b("2001:db9::1")));
		Set<Block> kept = Block.collapse(blocks);
		assertEquals(Set.of(b("198.51.100.0/24"), b("203.0.113.0/25"), b("203.0.113.128/25"), b("2001:db8::/32"),
				b("2001:db9::1")), kept);
		assertTrue(Block.collapse(List.of()).isEmpty());
	}
}
