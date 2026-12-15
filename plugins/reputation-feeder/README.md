# Reputation feeder - published address lists as `conf/lists/`

Keeps address lists current from sources that publish them, so a guard or bot rule can treat a request by where it
comes from:

- **Tor exits** - the Tor Project's bulk exit list;
- **the Spamhaus DROP lists** - netblocks "leased or stolen by professional spam or cyber-crime operations";
- **AWS, Google Cloud and Azure ranges** - where rented machines live, and with them most scrapers;
- **any other list** in a format it reads, from a URL you name.

```
# conf/guard-rules.conf
drop      | client-ip:@lists/spamhaus-drop.txt             | reject:403 | dry-run
dc-search | client-ip:@lists/datacenter.txt ; uri~^/search | pace:6/1m else reject:429 Crawl slower | dry-run
```

Manifest: `id = reputation-feeder`, `kinds = manage`, `config = reputation-feeder.conf`. It decides nothing and sees no
request: it fetches on the node's `PluginContext.scheduler()` and writes through `PluginContext.writeList` - the core's
`client-ip:` rule decides, and sees a new list at once, without a reload.

**It does nothing until `conf/reputation-feeder.conf` names a feed.** A node that calls out to third parties should
have been told to.

## These lists restrict people - so the plugin fails open

The [crawler feeder](../crawler-feeder/) keeps lists that *exempt* (a real Googlebot), so it never empties one. The
lists here are read by rules that refuse, challenge or slow, where a stale or wrong entry hits a person. So every
failure ends with **fewer** addresses on a list, never more and never stale ones:

| what happens | what the plugin does |
|---|---|
| a fetch fails, or its result is not what the feed publishes | the feed keeps its last good result; the reason is in status |
| a feed's publisher has not confirmed it for `max-age` | the feed's blocks **leave the list**; logged at ERROR, again every 10 minutes, and the node shows the plugin as `degraded` (a 2.16.0 node - [below](#being-told-that-a-feed-expired)) |
| the node shuts down | every list the plugin keeps is **emptied** - and written again from its data directory at the next start, before any fetch |
| the plugin is disabled | nothing is enforced: the lists were emptied at the last shutdown |
| a feed has nothing yet | the list is written with the other feeds' blocks |

So read these lists positively. `!client-ip:@lists/datacenter.txt` turns every failure above into a restriction.

## Config

```hocon
# conf/reputation-feeder.conf - read whole or refused whole
feeds = [
  { source = tor-exits }                                   # lists/tor-exits.txt
  { source = spamhaus-drop }                               # lists/spamhaus-drop.txt
  { source = spamhaus-drop-v6, list = spamhaus-drop }      # the same list
  { source = aws,   list = datacenter }                    # lists/datacenter.txt = the three together
  { source = gcp,   list = datacenter }
  { source = azure, list = datacenter }
  # anything else in a format the plugin reads
  { name = hosting, list = datacenter, url = "https://mirror.example/hosting.txt", format = text, every = 24h }
]
never = ["203.0.113.0/24", "2001:db8:40::/48"]   # no list may share an address with these
timeout = 30s                                    # connecting, and the whole answer; 1s..5m
```

HOCON: put each feed on a line of its own (or separate them with commas) - two objects side by side on one line are
*merged*. Quote an address: an unquoted `:` is not part of a string.

### A feed

- **`source`** - a preset (below): its URL, format, schedule and bounds. Or, without one, **`name`**, **`url`** and
  **`format`** of your own. A preset may be given another `name` (two `aws` feeds with different `regions`) and another
  `url` - your own mirror, for a node with no way out.
- **`list`** - `conf/lists/<list>.txt` (lower case letters, digits, `.`, `_`, `-`); the feed's name unless you say
  otherwise. **Several feeds may name one list - the list is their union.** That is how one `datacenter` rule covers
  several providers: a rule's conditions are AND-ed and `client-ip:@` takes one file.
- **`format`** -
  `text` (one address or CIDR block per line; `#` and `;` start a comment, also after an entry),
  `prefixes` (`{"prefixes":[{"ipv4Prefix":…},{"ipv6Prefix":…}]}` - Google's, Bing's, Apple's, OpenAI's),
  `aws` (AWS's `ip-ranges.json`),
  `azure` (Azure's service tags file),
  `spamhaus` (the DROP JSON: one record per line, then a metadata record).
- **`url`** - `https`; plain `http` only to a loopback host. A redirect is not followed.
- **`every`** - how often it is fetched, 1m..30d (a preset has a floor, below).
- **`max-age`** - how long a result is enforced without the publisher confirming it: at least twice `every`, at most
  365d.
- **`min-entries` / `max-entries`** - a result with fewer or more blocks (after the filters) is refused.
- `aws` only: **`services`** (default `[EC2]`), **`except-services`**, **`regions`**. `azure` only: **`tags`** (default
  `[AzureCloud]`), **`except-tags`**. `prefixes` only: **`scopes`**.

At most 32 feeds and 8 lists.

### The presets

| `source` | fetched from | `every` (floor) | `max-age` | blocks (min .. max) |
|---|---|---|---|---|
| `tor-exits` | `https://check.torproject.org/torbulkexitlist` | 1h (30m) | 2d | 200 .. 10,000 |
| `spamhaus-drop` | `https://www.spamhaus.org/drop/drop_v4.json` | 24h (24h) | 7d | 100 .. 10,000 |
| `spamhaus-drop-v6` | `https://www.spamhaus.org/drop/drop_v6.json` | 24h (24h) | 7d | 1 .. 10,000 |
| `aws` | `https://ip-ranges.amazonaws.com/ip-ranges.json` | 24h (1h) | 30d | 500 .. 50,000 |
| `gcp` | `https://www.gstatic.com/ipranges/cloud.json` | 24h (1h) | 30d | 100 .. 50,000 |
| `azure` | the file linked from `https://www.microsoft.com/en-us/download/details.aspx?id=56519` | 24h (1h) | 30d | 500 .. 50,000 |

A custom feed: `every = 24h`, `max-age = 7d`, 1 .. 50,000.

### `never`

Addresses and blocks you vouch for - offices, the origin, a partner's callback range. They are **cut out exactly**: a
feed's block that holds a `never` address stays on the list without it (a /24 around a vouched-for /26 becomes a /25
and a /26), and one wholly inside a `never` block is left out. Status counts the blocks touched as `protectedBlocks`.
Changing `never` rewrites the lists at the reload, without a fetch.

## What each list is, and what to do with it

**Order is everything: exemptions, then verified crawlers, then reputation.** And every rule starts as a `dry-run`
(the node's guard-getting-started §6).

```
# conf/guard-rules.conf
monitoring   | client-ip:@monitoring.txt                                     | allow
googlebot-ok | ua~(?i)googlebot ; client-ip:@lists/googlebot.txt             | allow     # crawler-feeder

drop         | client-ip:@lists/spamhaus-drop.txt                            | reject:403 | dry-run
tor-write    | client-ip:@lists/tor-exits.txt ; method:POST ; uri~^/(login|register|checkout) | challenge pow else reject:403 | dry-run
dc-search    | client-ip:@lists/datacenter.txt ; uri~^/search                | pace:6/1m else reject:429 Crawl slower | dry-run
```

```
# conf/bots.conf - or only measure first: a type of its own shows the share in the request log
@type datacenter like guest
datacenter   | client-ip:@lists/datacenter.txt | datacenter
```

- **Spamhaus DROP** is built to be dropped whole - the one list here where `reject:403` on everything is the intended
  use. Their terms still ask that the lists are not imported into a filter without review: run it as a dry run first
  and read what it would have refused.
- **Tor exits** are addresses Tor traffic leaves from. People use Tor to read; the Tor Project asks operators to weigh
  what banning it loses. Restrict writes - sign-up, login, checkout - or challenge; leave the catalogue alone. The list
  is **IPv4 only**: there is no official list of IPv6 exits, so a Tor user exiting over IPv6 is not matched.
- **Cloud ranges** hold scrapers - and corporate proxies and VPNs, uptime and SEO monitors, payment and webhook
  callbacks, link unfurlers, AI assistants fetching a page for a person, and quite possibly your own origin, CI and
  back office. A datacenter address is a **signal to combine with a path and a rate, never a verdict**. And the three
  presets are not "every datacenter": most cheap scraping comes from hosting companies that publish no range file.

Put the narrow, cheap condition where it prunes - conditions short-circuit left to right, and a `uri~` that fails
spares the list lookup.

### AWS: which services

`AMAZON` is every AWS range; the other services are subsets. The feed takes **`services = [EC2]`** - instances, NAT
gateways, Lambda and Fargate egress - and then **cuts out the addresses of `except-services`**, by default
`ROUTE53_HEALTHCHECKS`, `ROUTE53_HEALTHCHECKS_PUBLISHING`, `CLOUDFRONT`, `CLOUDFRONT_ORIGIN_FACING` and
`GLOBALACCELERATOR`, whatever `regions` says:

- the Route 53 health checkers are very often your own - a rule that slows them marks the site unhealthy;
- CloudFront's and Global Accelerator's addresses are proxies with visitors behind them.

Exactly those addresses: AWS lists whole /11s for EC2 with a health checker's /26 inside, and leaving such a block
out whole would lose a fifth of EC2 (on the file of 2026-12-15: 4,520 EC2 blocks become 6,152, holding 99.9 % of EC2's
IPv4 addresses and none of the excepted services'). A service or region the file does not have refuses the result
(most often it was renamed) - an **excepted** one too: without it, the addresses it used to cut out would go on the
list.

### Azure: a file without an address of its own

Azure's ranges are in `ServiceTags_Public_<date>.json`, published weekly at an address that changes every time. The
`azure` source reads Microsoft's download page, takes from it **only** a link of exactly that shape on
`download.microsoft.com` - the newest, if there are several - and fetches that file. The same file as last time is
the publisher confirming what the feed holds, and is not downloaded again.

It takes **`tags = [AzureCloud]`** (every datacenter public address; `AzureCloud.westeurope` and the like narrow it)
and cuts out the addresses of **`except-tags`**, by default `AzureFrontDoor.Frontend`, `AzureFrontDoor.Backend`,
`AzureFrontDoor.FirstParty`, `AzureTrafficManager` and `ApplicationInsightsAvailability`: Front Door is a proxy with
visitors behind it (its backend addresses are what a node behind Front Door sees every visitor as), and the other two
are probes that are very often your own. A tag the file does not have refuses the result.

If Microsoft redesigns the page, the feed fails as any feed does - it keeps what it holds until `max-age`, and its
`lastError` says `no ServiceTags_Public link on the page`. Until the plugin follows, mirror the file and name it:
`{ source = azure, url = "https://mirror.example/ServiceTags_Public.json" }` - a `url` of your own is the file itself,
and no page is read.

### The one thing this plugin cannot see

A node behind a CDN or a load balancer that is **not** in `front-cache.client-ip.trusted-proxies` sees every visitor as
the proxy. If the proxy is hosted in a cloud, `client-ip:@lists/datacenter.txt` then matches **every request**. A dry
run that matches most of a site's traffic is that misconfiguration, not a discovery about the audience - fix the
trusted proxies (guard-getting-started §5.1) before letting the rule act.

## What it never does

- **Take a result that is not the feed's.** Refused whole, the last good one kept, the reason in status: a status
  other than 200 (a redirect is not followed), a body over the format's cap (2 MiB for `text` and `spamhaus`, 16 MiB
  otherwise), another shape, **one entry that is not an address or a CIDR block**, a DROP file without its metadata
  record or with another count than it states (a file cut short), fewer blocks than `min-entries` or more than
  `max-entries`, a block wider than an IPv4 /8 or an IPv6 /16, a block in loopback, private, shared (100.64/10),
  link-local or multicast space.
- **Write a part of a list.** A union over the node's 100,000 lines is refused and the list kept - which half of a
  provider to leave out is not a plugin's decision. Narrow a feed (`regions`) or split the list.
- **Overwrite or empty a list it does not manage.** `writeList` writes `# managed by plugin reputation-feeder` as the
  first line and never replaces a file without it. The refusal is the list's `writeError`, and the node reports the
  plugin `degraded`.
- **Follow a link, or put fetched text on a list.** The one link ever taken from fetched content is Azure's file, by
  its exact shape, on Microsoft's download host. Nothing from a body reaches a list but addresses; the one exception
  is a publisher's notice, written as a comment, reduced to one line of printable ASCII.
- **Fetch more often than a publisher allows** - on any path. `every` below a preset's floor refuses the config, and
  neither a restart, a reload nor `reputation-feeder-refresh` attempts a feed sooner after its last attempt than its
  gap: an hour for Spamhaus ("automated downloads must be at least one hour apart"), ten minutes for the other
  presets, a minute for a URL of your own.
- **Say anything about the node.** A request carries `User-Agent: frontcache-reputation-feeder/<version>` and nothing
  else; an unchanged feed is asked for conditionally (`If-None-Match` / `If-Modified-Since`).
- **Use a library the node does not show a dropped-in plugin**: its JSON reader is its own, its HTTP client the JDK's.

A feed never fetched before is fetched within a minute of the start, and a due one within a tenth of its `every` -
a fleet started together does not arrive at one host in one second. A fetch that fails is tried again at the next
`every`.

A killed node leaves its lists as they were. When removing the plugin for good, delete `conf/lists/<list>.txt` too.

## Management actions

- `reputation-feeder-status` - each feed: source, url, list, last attempt and success, when its blocks last changed,
  blocks held, the publisher's token, valid until, expired or not, last error, consecutive failures, `notBefore` (a
  refresh is refused until then), seconds to the next fetch, and the counts `fetched`, `unchanged` (a 304), `refused`
  (a result not taken), `failed` (no result); each list: blocks written, `covered` (left out because another block
  holds them), `protectedBlocks` (a `never` block was cut out of them), `writeError`. At the top, `health` - the
  expired feeds, as the node is told; null with none - and `healthReported`: whether this node takes that report.
- `reputation-feeder-refresh[&feed=<name>]` - fetch now, every feed or one; a feed asked for too soon is named in
  `notes` and not fetched. Write-gated: it rewrites `conf/lists`.
- `reputation-feeder-lookup&address=<ip>` - "why was this customer challenged?": each feed holding the address, the
  block that holds it, what the source says of the block (`label`: a DROP listing's SBL id, an AWS region and service,
  an Azure tag, a Google Cloud scope, the comment after an entry of a `text` feed), and whether the address is
  `listed` now - with a `note` when it is not (the feed expired, the address is in `never`, the list was not written).
  Reads only, and keeps nothing.

## Metrics

On the node's `/fc-metrics`, read at scrape time; the labels are the config's feed and list names.

| series | |
|---|---|
| `frontcache_reputation_feed_entries{feed}` | address blocks the feed's last good result holds |
| `frontcache_reputation_feed_age_seconds{feed}` | since the publisher last gave or confirmed it |
| `frontcache_reputation_feed_expired{feed}` | 1 while the result is past `max-age` and its blocks are off the list |
| `frontcache_reputation_feed_fetches_total{feed, outcome}` | `ok`, `unchanged`, `refused`, `failed` |
| `frontcache_reputation_list_blocks{list}` | address blocks the list file holds |
| `frontcache_reputation_list_protected{list}` | blocks a `never` block was cut out of |

A list is written only when its content changes, so its comments say when a feed's blocks last *changed*; when a feed
was last *confirmed*, and until when it is valid, is in status.

## Being told that a feed expired

An expired feed changes what the node enforces - a rule on its list stops matching - and does it silently. Two ways to
be told:

- **The node's own plugin state, as of Frontcache 2.16.0.** While a feed is expired the plugin tells the node
  (`PluginContext.reportHealth`), and the node reports it as **`degraded`** with the reason - which feed, which list,
  when it was last confirmed, the last error: the console's Plugins screen shows a red panel, `get-node-stats` the
  state and reason, `frontcache_plugin_state{plugin="reputation-feeder"}` reads 0, and a `plugin.state` event says
  `degraded`, then `started` once every feed is confirmed again. It is the state a list that cannot be written gives,
  so whatever watches that covers this - with Frontcache Pro's alerts, add `reputation-feeder` to the `plugin` list
  of the `plugin-down` rule. The plugin keeps running and fetching all the while; a feed that fails and is still
  within its `max-age` is not reported - it is doing its job.
- **`frontcache_reputation_feed_expired == 1`** in Prometheus, on any node - and the only one of the two **before
  2.16.0**: the plugin runs there as it always did, `reputation-feeder-status` says `healthReported: false`, and an
  expired feed is in the log, the status and this series only.

## Credits and terms

- **Spamhaus DROP** - data © The Spamhaus Project, used under their
  [DROP terms](https://www.spamhaus.org/drop/terms/): free of charge, credit to The Spamhaus Project, the date and
  copyright text kept with the data (the plugin writes the file's own notice above the blocks, in the list and in its
  data directory), no more than one download a day. This plugin ships none of their data; each node fetches for
  itself. Read their terms before enabling the feed - using it is your agreement with them, not this plugin's.
- **Tor exit list** - published by the Tor Project at `check.torproject.org`.
- **AWS**, **Google Cloud** and **Azure** publish their ranges for this kind of use; none states a fetch limit.

All five publishers were fetched through the plugin on 2026-12-15 and every file read as its format expects: 1,360
Tor exits, 1,753 + 90 DROP blocks, 6,152 AWS blocks, 1,169 Google Cloud blocks, 15,241 Azure blocks - a `datacenter`
list of the three clouds is 22,562 blocks. Tor, AWS and Google answered a conditional request with `304`.

## Build and install

```sh
./gradlew build   # Java 25, Gradle 9.7; -PfrontcacheMavenLocal against an unreleased core
```

Put `build/libs/frontcache-plugin-reputation-feeder-0.1.0.jar` in `FRONTCACHE_HOME/plugins/reputation-feeder/`, write
`conf/reputation-feeder.conf`, then in `conf/frontcache.properties`:

```properties
front-cache.plugins = reputation-feeder
front-cache.plugins.reputation-feeder.sha256 = <./gradlew sha256>
```

and restart the node (2.13.0 or later; an expired feed shows as a degraded plugin from 2.16.0). Its tests run the feeds against a loopback HTTP server, on a clock of their
own, with samples written for them in documentation address space - no network, and no publisher's data in the
repository. They run with `./gradlew build`, here or at the repository root.
