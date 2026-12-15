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

import java.util.ArrayList;
import java.util.List;

import org.frontcache.io.ActionResponse;

/**
 * {@code reputation-feeder-lookup&address=<ip>}: the blocks holding the address, feed by feed. Written as JSON by the
 * node. No hit means no feed holds the address - not that it is unknown to the publishers of feeds not configured.
 */
public class FeederLookupResponse extends ActionResponse {

	/**
	 * One block of one feed holding the address.
	 *
	 * @param source the feed's preset, or null for a feed written out
	 * @param label  what the source says of the block - a listing's id, a region and service, a tag; null with nothing
	 * @param listed whether the feed puts the address on its list now
	 * @param note   why it does not - the feed expired, the address is in {@code never}, the list was not written;
	 *               null when listed
	 */
	public record Hit(String feed, String source, String list, String block, String label, boolean listed, String note) {
	}

	private String address;
	private final List<Hit> hits = new ArrayList<>();

	public String getAddress() {
		return address;
	}

	public void setAddress(String address) {
		this.address = address;
	}

	public List<Hit> getHits() {
		return hits;
	}
}
