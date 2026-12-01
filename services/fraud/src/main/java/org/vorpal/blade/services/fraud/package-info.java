/// Fraud Detection: finds fraud that shows only across calls, and lists its
/// sources for Call Blocking.
///
/// [FraudSipServlet] loads `fraud.json` and starts the [Detector], which every
/// `intervalSeconds` reads a window of calls back from the analytics database
/// ([CallReader]), runs the rules over them ([ProbeRule]), writes what they find
/// to `blocked_sources` through the framework's
/// [org.vorpal.blade.framework.v3.block.BlockList] and publishes
/// `org.vorpal.blade.services.fraud.sourceFlagged` for each source newly listed.
///
/// One rule so far, the dial-plan probe. Rules are pure functions of a list of
/// [CallRecord]s, so each is tested by replaying recorded calls.
package org.vorpal.blade.services.fraud;
