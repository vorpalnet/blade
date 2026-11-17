package org.vorpal.blade.framework.v3.access;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.vorpal.blade.framework.v3.security.AccessEvaluator;
import org.vorpal.blade.framework.v3.security.AccessPolicy;

/// An application's settings that carry an `access` section: who may read
/// what in the calls the application shows ([AccessPolicy]).
///
/// **No policy is open.** A settings file whose `access` is absent or null
/// lets anyone signed in read everything; an application with nothing worth
/// guarding needs no section at all. A policy that is present denies by
/// default: a rule must grant each permission, and an empty rule list grants
/// none.
///
/// **Sensitive applications start guarded.** Their settings class gives
/// `access` a starting value (`Access.defaultPolicy()` for the dashboard,
/// Trace and Logs; the sample's rules for Recordings and Audit), so a file
/// that leaves the section out gets those rules, not an open door. Only an
/// explicit `"access": null` opens one of them.
///
/// **Settings that never loaded are closed.** With no settings object at all
/// the deployment is broken, not open: [#policyOf] answers with a policy that
/// grants nothing.
///
/// **Open is said out loud.** On every load the settings manager logs
/// [#warnings]: an application left open, and permit names that grant
/// nothing (a typo such as `phi:transcripts` would otherwise fail silently).
public interface AccessSettings {

	/// The application's policy; null for none, which is open.
	AccessPolicy getAccess();

	/// The policy to apply for `settings`: theirs, null (open) when they set
	/// none, and one that grants nothing when there are no settings to read.
	static AccessPolicy policyOf(AccessSettings settings) {
		return (settings == null) ? new AccessPolicy() : settings.getAccess();
	}

	/// An evaluator for [#policyOf].
	static AccessEvaluator evaluator(AccessSettings settings) {
		return new AccessEvaluator(policyOf(settings));
	}

	/// What an operator should hear about these settings when they load: each
	/// way they are open, and each permit entry that names no permission.
	/// Empty when there is nothing to say.
	static List<String> warnings(AccessSettings settings) {
		List<String> out = new ArrayList<>();
		if (settings == null) {
			return out;
		}
		AccessPolicy policy = settings.getAccess();
		if (policy == null) {
			out.add("no access policy: every signed-in user may read what was said");
		} else {
			Set<String> unknown = policy.unknownPermissions();
			if (!unknown.isEmpty()) {
				out.add("access rules permit names that grant nothing: " + String.join(", ", unknown));
			}
		}
		if (settings instanceof GrantSettings && ((GrantSettings) settings).getGrants() == null) {
			out.add("no grants: every signed-in user sees every call");
		}
		return out;
	}
}
