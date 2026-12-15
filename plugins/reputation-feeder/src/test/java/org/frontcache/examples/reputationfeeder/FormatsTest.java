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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.frontcache.plugin.testkit.PluginHarness;
import org.junit.Test;

/**
 * The parsers on bodies in each publisher's shape, and on what must be refused. The samples are written for the
 * tests in documentation address space - no publisher's data is copied here.
 */
public class FormatsTest {

	/** AWS's ip-ranges.json: its keys and nesting, with services as the real file names them. */
	static final String AWS = """
			{
			  "syncToken": "1797349025",
			  "createDate": "2026-12-15-15-37-05",
			  "prefixes": [
			    {"ip_prefix": "198.51.100.0/24", "region": "eu-west-1", "service": "AMAZON", "network_border_group": "eu-west-1"},
			    {"ip_prefix": "198.51.100.0/24", "region": "eu-west-1", "service": "EC2", "network_border_group": "eu-west-1"},
			    {"ip_prefix": "203.0.113.0/24", "region": "us-east-1", "service": "AMAZON", "network_border_group": "us-east-1"},
			    {"ip_prefix": "203.0.113.0/24", "region": "us-east-1", "service": "EC2", "network_border_group": "us-east-1"},
			    {"ip_prefix": "203.0.113.64/26", "region": "us-east-1", "service": "ROUTE53_HEALTHCHECKS", "network_border_group": "us-east-1"},
			    {"ip_prefix": "192.0.2.0/25", "region": "GLOBAL", "service": "CLOUDFRONT", "network_border_group": "GLOBAL"},
			    {"ip_prefix": "192.0.2.0/24", "region": "us-east-1", "service": "EC2", "network_border_group": "us-east-1"},
			    {"ip_prefix": "192.0.2.128/25", "region": "ap-south-1", "service": "S3", "network_border_group": "ap-south-1"},
			    {"ip_prefix": "198.18.0.0/24", "region": "ap-south-1", "service": "EC2", "network_border_group": "ap-south-1"},
			    {"ip_prefix": "198.19.1.0/24", "region": "us-east-1", "service": "ROUTE53_HEALTHCHECKS_PUBLISHING", "network_border_group": "us-east-1"},
			    {"ip_prefix": "198.19.2.0/24", "region": "GLOBAL", "service": "CLOUDFRONT_ORIGIN_FACING", "network_border_group": "GLOBAL"},
			    {"ip_prefix": "198.19.3.0/24", "region": "GLOBAL", "service": "GLOBALACCELERATOR", "network_border_group": "GLOBAL"}
			  ],
			  "ipv6_prefixes": [
			    {"ipv6_prefix": "2001:db8:1000::/40", "region": "eu-west-1", "service": "EC2", "network_border_group": "eu-west-1"},
			    {"ipv6_prefix": "2001:db8:2000::/40", "region": "GLOBAL", "service": "CLOUDFRONT", "network_border_group": "GLOBAL"}
			  ]
			}
			""";

	/** Google's cloud.json. */
	static final String GCP = """
			{
			  "syncToken": "1797343530532",
			  "creationTime": "2026-12-15T06:05:30.532466",
			  "prefixes": [
			    {"ipv4Prefix": "198.51.100.0/22", "service": "Google Cloud", "scope": "africa-south1"},
			    {"ipv4Prefix": "203.0.113.0/24", "service": "Google Cloud", "scope": "us-east1"},
			    {"ipv6Prefix": "2001:db8:4000::/44", "service": "Google Cloud", "scope": "us-east1"},
			    {"ipv4Prefix": "203.0.113.0/24", "service": "Google Cloud", "scope": "us-east1"}
			  ]
			}
			""";

	/** The Spamhaus DROP JSON: a record per line, then the metadata record. */
	static final String DROP = """
			{"cidr":"198.51.100.0/24","sblid":"SBL000001","rir":"ripencc"}
			{"cidr":"203.0.113.0/25","sblid":"SBL000002","rir":"apnic"}
			{"cidr":"2001:db8:5000::/36","sblid":"SBL000003","rir":"arin"}
			{"type":"metadata","timestamp":1797346604,"size":190,"records":3,"copyright":"(c) 2026 The Example Project","terms":"https://drop.example/terms/"}
			""";

	/** The Tor bulk exit list: bare addresses. */
	static final String TOR = "198.51.100.25\n203.0.113.81\n198.51.100.4\n203.0.113.81\n";

	private static FeederConfig.Feed feed(String hocon) throws Exception {
		return FeederConfig.parse(PluginHarness.parseConfig("feeds = [ " + hocon + " ]", "conf/reputation-feeder.conf")).feeds()
				.get(0);
	}

	private static FeederConfig.Feed custom(String format, String more) throws Exception {
		return feed("{ name = f, url = \"https://feeds.example/f\", format = " + format + more + " }");
	}

	private static List<String> texts(Formats.Parsed parsed) {
		return parsed.blocks().stream().map(Block::text).toList();
	}

	private static Formats.Parsed parse(FeederConfig.Feed feed, String body) throws Formats.Refused {
		return Formats.parse(feed, body.getBytes(StandardCharsets.UTF_8));
	}

	private static void refused(FeederConfig.Feed feed, String body, String because) {
		try {
			Formats.Parsed parsed = parse(feed, body);
			fail("taken, and should be refused (" + because + "): " + texts(parsed));
		} catch (Formats.Refused e) {
			assertTrue("the reason '" + e.getMessage() + "' should say: " + because, e.getMessage().contains(because));
		}
	}

	// ---- text ----------------------------------------------------------------------------------------------------

	@Test
	public void textIsOneAddressOrBlockPerLineEachOnce() throws Exception {
		Formats.Parsed tor = parse(custom("text", ""), TOR);
		assertEquals(List.of("198.51.100.25", "203.0.113.81", "198.51.100.4"), texts(tor));
		assertNull(tor.token());

		Formats.Parsed commented = parse(custom("text", ""), "# a list\r\n; another comment\r\n\r\n198.51.100.0/24 ; SBL1\r\n"
				+ "  2001:db8::/32   # v6\n203.0.113.7");
		assertEquals(List.of("198.51.100.0/24", "2001:db8::/32", "203.0.113.7"), texts(commented));
	}

	@Test
	public void aTextThatIsNotAListIsRefusedWhole() throws Exception {
		FeederConfig.Feed text = custom("text", "");
		refused(text, "198.51.100.25\nevil.example.com\n", "line 2 is not an address");
		refused(text, "<html><body>502 Bad Gateway</body></html>", "line 1");
		refused(text, "198.51.100.25\n198.51.100.26 198.51.100.27\n", "line 2");
		refused(text, "", "an empty list is never taken");
		refused(text, "# nothing today\n", "an empty list is never taken");
	}

	// ---- prefixes --------------------------------------------------------------------------------------------------

	@Test
	public void prefixesIsGooglesShapeWithItsSyncToken() throws Exception {
		Formats.Parsed all = parse(custom("prefixes", ""), GCP);
		assertEquals(List.of("198.51.100.0/22", "203.0.113.0/24", "2001:db8:4000::/44"), texts(all));
		assertEquals("1797343530532", all.token());

		assertEquals(List.of("203.0.113.0/24", "2001:db8:4000::/44"), texts(parse(custom("prefixes", ", scopes = [us-east1]"), GCP)));
		// a file without scopes (a crawler's) reads the same, and a /32 is written as the address
		assertEquals(List.of("198.51.100.7"), texts(parse(custom("prefixes", ""), "{\"prefixes\":[{\"ipv4Prefix\":\"198.51.100.7/32\"}]}")));
	}

	@Test
	public void aPrefixesFileInAnotherShapeIsRefused() throws Exception {
		FeederConfig.Feed prefixes = custom("prefixes", "");
		refused(prefixes, "{\"items\": []}", "no \"prefixes\" list");
		refused(prefixes, "{\"prefixes\": []}", "an empty list is never taken");
		refused(prefixes, "{\"prefixes\": [\"198.51.100.0/24\"]}", "not an object");
		refused(prefixes, "{\"prefixes\": [{\"ipv4Prefix\": \"198.51.100.0/24\"}, {\"ipv4Prefix\": \"evil.example.com\"}]}",
				"no ipv4Prefix or ipv6Prefix that is a CIDR block");
		refused(prefixes, "{\"prefixes\": [{\"ipv4Prefix\": \"198.51.100.0/24\\n10.0.0.0/8\"}]}", "CIDR block");
		refused(prefixes, GCP.substring(0, GCP.length() / 2), "not JSON");
		refused(prefixes, "[]", "not a JSON object");
		refused(custom("prefixes", ", scopes = [us-east1, mars-north1]"), GCP, "no scope 'mars-north1'");
	}

	// ---- aws -------------------------------------------------------------------------------------------------------

	@Test
	public void awsTakesEc2WithoutTheAddressesOfAHealthCheckerOrACdn() throws Exception {
		// the preset asks for 500 blocks; the sample holds a handful
		Formats.Parsed ec2 = parse(feed("{ source = aws }"), AWS, 1);
		// 203.0.113.0/24 holds a Route 53 health checker's /26, 192.0.2.0/24 a CloudFront /25: exactly those are cut out
		assertEquals(List.of("198.51.100.0/24", "203.0.113.128/25", "203.0.113.0/26", "192.0.2.128/25", "198.18.0.0/24",
				"2001:db8:1000::/40"), texts(ec2));
		assertEquals("1797349025", ec2.token());
	}

	private static Formats.Parsed parse(FeederConfig.Feed feed, String body, int minEntries) throws Exception {
		FeederConfig.Feed small = new FeederConfig.Feed(feed.name(), feed.source(), feed.url(), feed.discover(), feed.format(),
				feed.list(), feed.every(), feed.maxAge(), feed.gap(), minEntries, feed.maxEntries(), feed.include(), feed.except(),
				feed.regions(), feed.scopes());
		return parse(small, body);
	}

	@Test
	public void awsByServiceAndRegion() throws Exception {
		FeederConfig.Feed s3 = custom("aws", ", services = [S3], except-services = []");
		assertEquals(List.of("192.0.2.128/25"), texts(parse(s3, AWS)));

		FeederConfig.Feed everything = custom("aws", ", services = [AMAZON], except-services = []");
		assertEquals(List.of("198.51.100.0/24", "203.0.113.0/24"), texts(parse(everything, AWS)));

		FeederConfig.Feed oneRegion = custom("aws", ", regions = [eu-west-1]");
		assertEquals(List.of("198.51.100.0/24", "2001:db8:1000::/40"), texts(parse(oneRegion, AWS)));

		// excepted whatever the regions: a health checker's addresses are cut out wherever it is listed
		FeederConfig.Feed usEast = custom("aws", ", regions = [us-east-1], except-services = [ROUTE53_HEALTHCHECKS]");
		assertEquals(List.of("203.0.113.128/25", "203.0.113.0/26", "192.0.2.0/24"), texts(parse(usEast, AWS)));
		String elsewhere = AWS.replace("203.0.113.64/26\", \"region\": \"us-east-1\"", "203.0.113.64/26\", \"region\": \"eu-west-1\"");
		assertEquals(List.of("203.0.113.128/25", "203.0.113.0/26", "192.0.2.0/24"), texts(parse(usEast, elsewhere)));

		// a mirror that keeps IPv4 only is still that file
		String v4Only = AWS.substring(0, AWS.indexOf("\"ipv6_prefixes\"")).stripTrailing().replaceAll(",$", "") + "}";
		assertEquals(List.of("198.51.100.0/24"), texts(parse(oneRegion, v4Only)));
	}

	@Test
	public void anAwsFileInAnotherShapeOrWithoutANamedServiceIsRefused() throws Exception {
		FeederConfig.Feed aws = custom("aws", "");
		refused(aws, GCP, "no ip_prefix that is a CIDR block");
		refused(aws, "{\"syncToken\": \"1\"}", "no \"prefixes\" list");
		refused(aws, AWS.replace("\"service\": \"EC2\"", "\"service\": \"EC2_NEW\""), "no service 'EC2'");
		refused(custom("aws", ", regions = [eu-west-9]"), AWS, "no region 'eu-west-9'");
		refused(aws, AWS.replace("198.18.0.0/24", "not-a-block"), "no ip_prefix that is a CIDR block");
		refused(aws, AWS.replace("2001:db8:1000::/40", "2001:db8:1000::/400"), "no ipv6_prefix that is a CIDR block");
		refused(custom("aws", ", services = [S3], except-services = [EC2]"), AWS, "an empty list is never taken");
		// an excepted service the file no longer has would put its addresses on the list
		refused(custom("aws", ", except-services = [CLOUDFRONT, GLOBALACCELERATOR_V2]"), AWS, "no service 'GLOBALACCELERATOR_V2'");
		refused(aws, AWS.replace("ROUTE53_HEALTHCHECKS_PUBLISHING", "R53_HC_PUBLISHING"), "no service 'ROUTE53_HEALTHCHECKS_PUBLISHING'");
	}

	// ---- azure -----------------------------------------------------------------------------------------------------

	/** Azure's service tags file: its keys and nesting, with tags as the real file names them. */
	static final String AZURE = """
			{
			  "changeNumber": 430,
			  "cloud": "Public",
			  "values": [
			    {"name": "ActionGroup", "id": "ActionGroup", "properties": {"changeNumber": 60, "region": "", "regionId": 0,
			      "platform": "Azure", "systemService": "ActionGroup", "addressPrefixes": ["not-read", 42], "networkFeatures": ["API"]}},
			    {"name": "AzureCloud", "id": "AzureCloud", "properties": {"changeNumber": 324, "region": "", "regionId": 0,
			      "platform": "Azure", "systemService": "", "addressPrefixes": ["198.51.100.0/24", "203.0.113.0/24", "192.0.2.0/25",
			      "2001:db8:6000::/36"], "networkFeatures": ["API", "NSG"]}},
			    {"name": "AzureCloud.westeurope", "id": "AzureCloud.westeurope", "properties": {"changeNumber": 7, "region": "westeurope",
			      "regionId": 18, "platform": "Azure", "systemService": "", "addressPrefixes": ["198.51.100.0/24"], "networkFeatures": []}},
			    {"name": "AzureFrontDoor.Frontend", "id": "AzureFrontDoor.Frontend", "properties": {"changeNumber": 3, "region": "",
			      "regionId": 0, "platform": "Azure", "systemService": "", "addressPrefixes": ["203.0.113.64/26"], "networkFeatures": []}},
			    {"name": "AzureFrontDoor.Backend", "id": "AzureFrontDoor.Backend", "properties": {"changeNumber": 3, "region": "",
			      "regionId": 0, "platform": "Azure", "systemService": "", "addressPrefixes": ["192.0.2.0/24", "2001:db8:6800::/40"],
			      "networkFeatures": []}},
			    {"name": "AzureFrontDoor.FirstParty", "id": "AzureFrontDoor.FirstParty", "properties": {"changeNumber": 3, "region": "",
			      "regionId": 0, "platform": "Azure", "systemService": "AzureFrontDoor", "addressPrefixes": ["198.19.4.0/24"],
			      "networkFeatures": []}},
			    {"name": "AzureTrafficManager", "id": "AzureTrafficManager", "properties": {"changeNumber": 3, "region": "",
			      "regionId": 0, "platform": "Azure", "systemService": "AzureTrafficManager", "addressPrefixes": ["198.19.5.0/24"],
			      "networkFeatures": []}},
			    {"name": "ApplicationInsightsAvailability", "id": "ApplicationInsightsAvailability", "properties": {"changeNumber": 3,
			      "region": "", "regionId": 0, "platform": "Azure", "systemService": "ApplicationInsightsAvailability",
			      "addressPrefixes": ["198.19.6.0/24"], "networkFeatures": []}}
			  ]
			}
			""";

	@Test
	public void azureTakesTheDatacenterTagWithoutFrontDoorsAndTheProbesAddresses() throws Exception {
		// the preset asks for 500 blocks; the sample holds a handful
		Formats.Parsed cloud = parse(feed("{ source = azure }"), AZURE, 1);
		// 203.0.113.0/24 holds a Front Door /26; 192.0.2.0/25 lies in Front Door's backend /24; the /36 holds its /40
		assertEquals(List.of("198.51.100.0/24", "203.0.113.128/25", "203.0.113.0/26", "2001:db8:6000::/37", "2001:db8:6c00::/38",
				"2001:db8:6a00::/39", "2001:db8:6900::/40"), texts(cloud));
		assertEquals("430", cloud.token());
		assertEquals("AzureCloud", cloud.labels().get(Block.parse("203.0.113.0/26")));

		assertEquals(List.of("198.51.100.0/24"), texts(parse(custom("azure", ", tags = [AzureCloud.westeurope]"), AZURE)));
		assertEquals(List.of("198.51.100.0/24", "203.0.113.0/24", "192.0.2.0/25", "2001:db8:6000::/36"),
				texts(parse(custom("azure", ", except-tags = []"), AZURE)));
		// a tag nobody asked for is not read - ActionGroup's entries are not addresses, and that is not this feed's concern
		assertEquals(List.of("198.19.5.0/24"), texts(parse(custom("azure", ", tags = [AzureTrafficManager], except-tags = []"), AZURE)));
	}

	@Test
	public void anAzureFileInAnotherShapeOrWithoutANamedTagIsRefused() throws Exception {
		FeederConfig.Feed azure = custom("azure", "");
		refused(azure, AWS, "no \"values\" list");
		refused(azure, "{\"values\": [{\"id\": \"x\"}]}", "has no name");
		refused(custom("azure", ", tags = [AzureCloud.mars]"), AZURE, "no tag 'AzureCloud.mars'");
		refused(azure, AZURE.replace("AzureTrafficManager", "AzureTrafficMgr"), "no tag 'AzureTrafficManager'");
		refused(custom("azure", ", tags = [ActionGroup]"), AZURE, "the tag 'ActionGroup' has an address prefix that is not a CIDR block");
		refused(azure, AZURE.replace("\"addressPrefixes\": [\"198.19.5.0/24\"]", "\"prefixes\": []"), "the tag 'AzureTrafficManager' has no addressPrefixes");
		refused(azure, AZURE.substring(0, AZURE.length() / 2), "not JSON");
		refused(custom("azure", ", tags = [AzureFrontDoor.Frontend], except-tags = [AzureCloud]"), AZURE, "an empty list is never taken");
	}

	@Test
	public void onlyTheNewestServiceTagsLinkOnMicrosoftsDownloadHostIsTakenFromThePage() throws Exception {
		String old = "https://download.microsoft.com/download/7/1/d/71d86715-5596-4529-9b13-da13a5de5b63/ServiceTags_Public_20261130.json";
		String current = "https://download.microsoft.com/download/7/1/d/71d86715-5596-4529-9b13-da13a5de5b63/ServiceTags_Public_20261207.json";
		String page = "<html><a href=\"" + old + "\">old</a> <a href=\"" + current + "\">Download</a> <a href=\"" + current
				+ "\">again</a> <a href=\"https://download.microsoft.com/download/x/ServiceTags_China_20271231.json\">china</a></html>";
		assertEquals(current, Formats.azureFile(page.getBytes(StandardCharsets.UTF_8)).toString());
		assertEquals("ServiceTags_Public_20261207.json", Formats.fileName(Formats.azureFile(page.getBytes(StandardCharsets.UTF_8))));

		for (String link : List.of("https://download.example.com/download/a/ServiceTags_Public_20261207.json",
				"http://download.microsoft.com/download/a/ServiceTags_Public_20261207.json",
				"https://download.microsoft.com.evil.example/download/a/ServiceTags_Public_20261207.json",
				"https://download.microsoft.com/download/a/../../etc/ServiceTags_Public_20261207.json",
				"https://download.microsoft.com/download/a/ServiceTags_Public_latest.json",
				"https://download.microsoft.com/download/a/ServiceTags_Public_20261207.exe",
				"https://download.microsoft.com/other/a/ServiceTags_Public_20261207.json",
				"https://download.microsoft.com/download/a/?next=ServiceTags_Public_20261207.json", "no link at all"))
		{
			try {
				fail("taken from a page, and should not be: " + Formats.azureFile(("<a href=\"" + link + "\">x</a>").getBytes(StandardCharsets.UTF_8)));
			} catch (Formats.Refused e) {
				assertTrue(e.getMessage(), e.getMessage().contains("no ServiceTags_Public link on the page"));
			}
		}
	}

	// ---- labels ----------------------------------------------------------------------------------------------------

	@Test
	public void whatTheSourceSaysOfABlockIsKeptForALookupAndWhatIsLeftOfABlockKeepsIt() throws Exception {
		assertEquals("SBL000002", parse(custom("spamhaus", ""), DROP).labels().get(Block.parse("203.0.113.0/25")));
		assertEquals("us-east1", parse(custom("prefixes", ""), GCP).labels().get(Block.parse("203.0.113.0/24")));
		Formats.Parsed text = parse(custom("text", ""), "198.51.100.0/24 ; SBL1\n203.0.113.7\n192.0.2.9 # a\tnote \u0007here\n");
		assertEquals("SBL1", text.labels().get(Block.parse("198.51.100.0/24")));
		assertNull(text.labels().get(Block.parse("203.0.113.7")));
		assertEquals("one line of printable ASCII", "a?note ?here", text.labels().get(Block.parse("192.0.2.9")));

		Formats.Parsed aws = parse(feed("{ source = aws }"), AWS, 1);
		assertEquals("eu-west-1 EC2", aws.labels().get(Block.parse("198.51.100.0/24")));
		assertEquals("us-east-1 EC2", aws.labels().get(Block.parse("203.0.113.128/25")));
		assertEquals("us-east-1 EC2", aws.labels().get(Block.parse("203.0.113.0/26")));
		assertEquals(aws.blocks().size(), aws.labels().size());
	}

	// ---- spamhaus ----------------------------------------------------------------------------------------------------

	@Test
	public void spamhausKeepsTheCopyrightAndTheDateWithTheData() throws Exception {
		Formats.Parsed drop = parse(custom("spamhaus", ""), DROP);
		assertEquals(List.of("198.51.100.0/24", "203.0.113.0/25", "2001:db8:5000::/36"), texts(drop));
		assertEquals("1797346604", drop.token());
		assertEquals(List.of("(c) 2026 The Example Project - 2026-12-15T14:56:44Z - https://drop.example/terms/"), drop.notices());
	}

	@Test
	public void aDropListCutShortOrMiscountedIsRefused() throws Exception {
		FeederConfig.Feed drop = custom("spamhaus", "");
		String[] lines = DROP.split("\n");
		refused(drop, lines[0] + "\n" + lines[1] + "\n", "no metadata record");
		refused(drop, lines[0] + "\n" + lines[3] + "\n", "counts 3 records, the answer holds 1");
		refused(drop, lines[0] + "\n" + lines[3] + "\n" + lines[1] + "\n", "follows the metadata record");
		refused(drop, lines[0] + "\n{\"cidr\":\"198.51.100.0/2", "line 2 is not a JSON object");
		refused(drop, "{\"cidr\":\"drop.example\",\"sblid\":\"SBL1\"}\n" + lines[3], "line 1 has no cidr");
		refused(drop, "{\"type\":\"metadata\",\"timestamp\":1,\"records\":0}", "an empty list is never taken");
		refused(drop, "{\"type\":\"header\"}\n" + DROP, "a type this plugin does not know");
		refused(drop, "<html>blocked</html>", "line 1 is not a JSON object");
		refused(drop, TOR, "line 1 is not a JSON object");
	}

	// ---- what every result must pass ---------------------------------------------------------------------------------

	@Test
	public void aResultOutOfBoundsTooWideOrInPrivateSpaceIsRefusedWhole() throws Exception {
		FeederConfig.Feed text = custom("text", ", min-entries = 2, max-entries = 3");
		refused(text, "198.51.100.25\n", "under min-entries 2");
		refused(text, "198.51.100.1\n198.51.100.2\n198.51.100.3\n198.51.100.4\n", "over max-entries 3");
		assertEquals(2, parse(text, "198.51.100.1\n198.51.100.2\n198.51.100.2\n").blocks().size());

		FeederConfig.Feed any = custom("text", "");
		refused(any, "198.51.100.1\n0.0.0.0/0\n", "wider than a list may hold (/8)");
		refused(any, "64.0.0.0/7\n", "wider than a list may hold");
		refused(any, "198.51.100.1\n::/0\n", "wider than a list may hold (/16)");
		refused(any, "198.51.100.1\n10.0.0.0/8\n", "private, loopback, link-local or multicast");
		refused(any, "198.51.100.1\n127.0.0.1\n", "private, loopback");
		refused(any, "198.51.100.1\n192.168.1.7\n", "private, loopback");
		refused(any, "198.51.100.1\nfd00::1\n", "private, loopback");
		refused(any, "198.51.100.1\n::1\n", "private, loopback");
		// a wide block that only holds private space is refused for that too
		refused(any, "8.0.0.0/8\n100.0.0.0/8\n", "100.0.0.0/8 is private");
	}
}
