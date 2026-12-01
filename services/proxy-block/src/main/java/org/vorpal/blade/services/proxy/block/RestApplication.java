package org.vorpal.blade.services.proxy.block;

import javax.ws.rs.ApplicationPath;
import javax.ws.rs.core.Application;

/// JAX-RS application for the block-list API, served at `/proxy-block/api/v1`.
///
/// Left empty, so the container scans for `@Path` classes ([BlockListRestAPI]).
/// The `@ApplicationPath` is what lets `web.xml` constrain exactly the API:
/// without it the container serves resources under `/resources`, which no
/// constraint names, and the API would answer anyone.
@ApplicationPath("/api")
public class RestApplication extends Application {
}
