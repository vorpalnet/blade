package org.vorpal.blade.framework.v3.access;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.vorpal.blade.framework.v3.security.AccessEvaluator;
import org.vorpal.blade.framework.v3.security.AccessPolicy;

/// An application's settings that carry an `access` section: who may read
/// what in the calls the application shows ([AccessPolicy]).
///
/// **No policy is the WebLogic administrators'.** Settings whose `access` is
/// null get [Access#defaultPolicy]: the WebLogic admin groups, signed in
/// through WebLogic, may read; nobody else. A section cleared by accident
/// falls back to the administrators, never to everyone. A policy that is
/// present denies by default: a rule must grant each permission, and an empty
/// rule list grants none.
///
/// **Sensitive applications start guarded.** Their settings class gives
/// `access` a starting value (`Access.defaultPolicy()` for the dashboard,
/// Trace and Logs; the sample's rules for Recordings and Audit), so a file
/// that leaves the section out gets those rules.
///
/// **Settings that never loaded are closed.** With no settings object at all
/// the deployment is broken, not open: [#policyOf] answers with a policy that
/// grants nothing.
///
/// **Said out loud.** On every load the settings manager logs [#warnings]: a
/// section left to the administrators' default, and permit names that grant
/// nothing (a typo such as `phi:transcripts` would otherwise fail silently).
public interface AccessSettings {

	/// The application's policy; null for none, which is the administrators'.
	AccessPolicy getAccess();

	/// The policy to apply for `settings`: theirs; [Access#defaultPolicy] when
	/// they set none; one that grants nothing when there are no settings to read.
	static AccessPolicy policyOf(AccessSettings settings) {
		if (settings == null) {
			return new AccessPolicy();
		}
		return settings.getAccess() != null ? settings.getAccess() : Access.defaultPolicy();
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
			out.add("no access policy: only the WebLogic administrators and the group Admin may read what was said");
		} else {
			Set<String> unknown = policy.unknownPermissions();
			if (!unknown.isEmpty()) {
				out.add("access rules permit names that grant nothing: " + String.join(", ", unknown));
			}
		}
		if (settings instanceof GrantSettings && ((GrantSettings) settings).getGrants() == null) {
			out.add("no grants: only the WebLogic admin roles see calls");
		}
		return out;
	}
}
