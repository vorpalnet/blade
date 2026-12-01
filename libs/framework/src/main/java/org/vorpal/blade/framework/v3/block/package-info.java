/// The block list Call Blocking enforces, and the indicator feeds beside it.
///
/// [org.vorpal.blade.framework.v3.block.BlockList] holds the site's own
/// entries: caller numbers and source addresses, each with a treatment and an
/// expiry, kept in the analytics schema. Every writer goes through it, so the
/// agent console, Fraud Detection and Call Blocking's REST API file entries
/// the same way and the lookup finds them.
///
/// [org.vorpal.blade.framework.v3.block.FeedPack] is the other source: a
/// signed, versioned pack of indicators written elsewhere (a honeypot, a fraud
/// desk) and loaded like an antivirus update. Packs never touch the site's
/// tables. [org.vorpal.blade.framework.v3.block.Feeds] verifies the packs in a
/// folder and [org.vorpal.blade.framework.v3.block.FeedIndex] matches a call
/// against them in memory. [org.vorpal.blade.framework.v3.block.FeedTool]
/// makes keys, signs packs, checks them, and fetches them over HTTPS.
package org.vorpal.blade.framework.v3.block;
