package org.vorpal.blade.framework.v3.access;

import java.util.List;

/// An application's settings that also say which calls each group sees: its
/// `grants` ([Grant]), beside the `access` policy for what may be read in
/// them ([AccessSettings]).
///
/// **No grants is the WebLogic admin roles'.** Settings whose `grants` is null
/// show every call to a viewer in a WebLogic admin role and none to anyone
/// else. A list that is present shows each viewer the union of their groups'
/// grants, and an empty list shows no one any call. The dashboard and Trace
/// start with [Access#defaultGrants], the same admin roles written out, so a
/// file that leaves `grants` out behaves the same.
///
/// A separate interface, not a method on [AccessSettings], so an application
/// with a policy and no grants (Recordings, Audit) gains no `grants` setting.
public interface GrantSettings extends AccessSettings {

	/// The application's grants; null for none: the WebLogic admin roles see every call.
	List<? extends Grant> getGrants();
}
