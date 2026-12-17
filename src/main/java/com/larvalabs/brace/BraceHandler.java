package com.larvalabs.brace;

import org.eclipse.jetty.http.DateGenerator;
import org.eclipse.jetty.http.DateParser;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpMethod;
import org.eclipse.jetty.http.MultiPart;
import org.eclipse.jetty.http.MultiPartFormData;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

public class BraceHandler extends org.eclipse.jetty.server.Handler.Abstract {

    private final Router router;
    private final List<Middleware.BoundBefore> beforeMiddleware;
    // Set post-construction by Brace.start() (avoids widening eight telescoping ctors);
    // immutable empty by default so tests constructing BraceHandler directly are unaffected.
    private List<Middleware.BoundBeforeSession> beforeSessionMiddleware = List.of();
    private final List<Middleware.BoundAfter> afterMiddleware;
    private final DatabaseFactory databaseFactory;
    private final String sessionSecret;
    private final SessionOptions sessionOptions;
    private final Stats stats;
    private final ErrorStore errorStore;
    private final List<StaticFileMapping> staticFileMappings;
    private final long maxUploadSize;
    private final Storage storage;
    private final TrustedProxies trustedProxies;
    private final byte[] htmxJs;
    private final String htmxEtag; // content-derived validator for the bundled htmx asset (L21)
    // M2: the bundled htmx CSRF helper (sends ${csrfMeta}'s token as X-CSRF-Token), served like htmx.
    private final byte[] csrfHtmxJs;
    private final String csrfHtmxEtag;
    // M6: the ops pages' script and stylesheets, served like htmx so the pages carry no inline
    // script or style and run under the ops Content-Security-Policy. Keyed by request path.
    private static final Map<String, BundledAsset> OPS_ASSETS = Map.of(
        "/__brace/ops.js", BundledAsset.load("ops.js", "text/javascript; charset=utf-8"),
        "/__brace/ops.css", BundledAsset.load("ops.css", "text/css; charset=utf-8"),
        "/__brace/ops-analytics.css", BundledAsset.load("ops-analytics.css", "text/css; charset=utf-8"));
    // M13: the liveness probe's path and body. See handle().
    static final String HEALTH_PATH = "/__brace/health";
    private static final byte[] HEALTH_BODY = "ok\n".getBytes(StandardCharsets.US_ASCII);
    // L3: dev mode is detected once at construction from the brace.mode system property —
    // the same signal Brace's startup banner uses. The mode isn't otherwise threaded into
    // the handler, and a property read here avoids widening eight telescoping constructors.
    private final boolean devMode;
    /**
     * Multipart parts above this spill to a temp file instead of the heap. Mutable for the same
     * reason {@code devMode} is a property read: eight telescoping public constructors is already
     * one too many to widen. {@link Brace} sets both before the server starts.
     */
    private long uploadMemoryThreshold = DEFAULT_UPLOAD_MEMORY_THRESHOLD;
    private Path uploadTempDir = DEFAULT_UPLOAD_TEMP_DIR;
    /**
     * Plain (non-multipart) bodies actually read off the wire. Visible for tests: H2 asserts a
     * request that declares no body never reaches the read or its buffer allocation.
     */
    final java.util.concurrent.atomic.LongAdder plainBodyReads = new java.util.concurrent.atomic.LongAdder();
    /**
     * Session cookies resolved (decrypted, when the request carries one) by {@link #buildSession}.
     * Visible for tests: H5 asserts at most one per request, and none on a route that never
     * touches the session.
     */
    final java.util.concurrent.atomic.LongAdder sessionDecrypts = new java.util.concurrent.atomic.LongAdder();

    static final long DEFAULT_MAX_UPLOAD_SIZE = 10 * 1024 * 1024; // 10MB

    /**
     * Default spill threshold. Chosen well below {@link #DEFAULT_MAX_UPLOAD_SIZE} so the default
     * configuration cannot pin 10 MB of heap per in-flight upload, and well above the size of the
     * uploads most apps actually take (avatars, CSVs, attachments), which stay in memory and never
     * touch the disk.
     */
    static final long DEFAULT_UPLOAD_MEMORY_THRESHOLD = 1024 * 1024; // 1MB

    static final Path DEFAULT_UPLOAD_TEMP_DIR =
        Path.of(System.getProperty("java.io.tmpdir"), "brace-uploads");

    /** Set by {@link Brace} before start; see {@link #uploadMemoryThreshold}. */
    void setUploadSpill(Path tempDir, long memoryThreshold) {
        this.uploadTempDir = tempDir;
        this.uploadMemoryThreshold = memoryThreshold;
        prepareUploadTempDir(tempDir);
    }

    /**
     * A static mapping as the handler serves it. {@code access} is the mapping's resolved
     * requirements (M3): empty for a mapping declared {@code .publicFiles()}, otherwise every
     * entry must pass before a file is looked up. {@link Brace#start()} builds these only from
     * mappings that declared one or the other.
     */
    record StaticFileMapping(String urlPrefix, String directory, StaticFiles mode, List<Access> access) {
        StaticFileMapping {
            access = List.copyOf(access);
        }

        /** A public mapping; for tests that build a handler directly. */
        StaticFileMapping(String urlPrefix, String directory, StaticFiles mode) {
            this(urlPrefix, directory, mode, List.of());
        }

        /** A public, trusted mapping; for tests that build a handler directly. */
        StaticFileMapping(String urlPrefix, String directory) {
            this(urlPrefix, directory, StaticFiles.TRUSTED, List.of());
        }

        boolean guarded() {
            return !access.isEmpty();
        }

        /**
         * Both public, or the same requirements in any order. Requirements are compared with
         * {@link Access#equals}: two {@code Access.session("userId", "/login")} calls are equal,
         * while a custom {@code Access.check(...)} or {@code Access.checkRequest(...)} is only
         * equal to itself (the fail-closed reading for a lambda).
         */
        boolean sameAccessAs(StaticFileMapping other) {
            return access.containsAll(other.access) && other.access.containsAll(access);
        }

        /** {@code public}, or the requirement labels joined with {@code +}; as {@link Route#accessLabel}. */
        String accessLabel() {
            if (access.isEmpty()) return "public";
            var labels = new ArrayList<String>();
            for (Access a : access) labels.add(a.label());
            return String.join(" + ", labels);
        }

        /** The mapping as a path pattern, for the banner and {@code /ops/routes}: {@code /assets/*}. */
        String pattern() {
            return urlPrefix.endsWith("/") ? urlPrefix + "*" : urlPrefix + "/*";
        }

        /** Whether {@code requestPath} is under this mapping's prefix, at a segment boundary (M1). */
        boolean covers(String requestPath) {
            if (!requestPath.startsWith(urlPrefix)) return false;
            // "/filesX" is not under "/files". Matches Middleware's path patterns, so a guard on
            // "/files/*" covers exactly what this serves.
            return requestPath.length() == urlPrefix.length() || urlPrefix.endsWith("/")
                || requestPath.charAt(urlPrefix.length()) == '/';
        }
    }

    void setBeforeSessionMiddleware(List<Middleware.BoundBeforeSession> middleware) {
        this.beforeSessionMiddleware = middleware;
    }

    /**
     * The app's WebSocket routes (method {@code WS}, a literal path, access resolved). They live
     * outside the {@link Router}, and an upgrade never reaches this handler, but a plain request
     * for a socket's path does: under a static mapping that path belongs to the socket route,
     * not to a file of the same name (M3 final review). Set by {@link Brace} before start.
     */
    private List<Route> webSocketRoutes = List.of();

    void setWebSocketRoutes(List<Route> routes) {
        this.webSocketRoutes = List.copyOf(routes);
    }

    /**
     * Every route that owns {@code path} whatever the request's method: the {@link Router}'s
     * routes whose pattern matches it, and a WebSocket route registered at it. Asked only after
     * no route matched the request's own method.
     */
    private List<Route> routesOwning(String path) {
        List<Route> owners = router.routesMatching(path);
        if (webSocketRoutes.isEmpty()) return owners;
        String canonical = path.length() > 1 && path.endsWith("/") ? Router.stripTrailingSlashes(path) : path;
        List<Route> all = null;
        for (Route ws : webSocketRoutes) {
            if (ws.pattern().equals(path) || ws.pattern().equals(canonical)) {
                if (all == null) all = new ArrayList<>(owners);
                all.add(ws);
            }
        }
        return all == null ? owners : all;
    }

    /**
     * True when a guarded mapping's prefix covers {@code rawPath} as written or with its dot
     * segments resolved; see where {@code guardedStatic} is set.
     */
    private boolean underGuardedMapping(String rawPath) {
        String resolved = Router.resolveDotSegments(rawPath);
        for (var mapping : staticFileMappings) {
            if (mapping.guarded() && (mapping.covers(rawPath) || mapping.covers(resolved))) return true;
        }
        return false;
    }

    /** Page-view analytics, or null when the app didn't enable it. Set by {@link Brace} before start. */
    private Analytics analytics;

    void setAnalytics(Analytics analytics) {
        this.analytics = analytics;
    }

    public BraceHandler(Router router,
                        List<Middleware.BoundBefore> beforeMiddleware,
                        List<Middleware.BoundAfter> afterMiddleware) {
        this(router, beforeMiddleware, afterMiddleware, null, null, null, null, null, List.of(), DEFAULT_MAX_UPLOAD_SIZE, null, null);
    }

    public BraceHandler(Router router,
                        List<Middleware.BoundBefore> beforeMiddleware,
                        List<Middleware.BoundAfter> afterMiddleware,
                        DatabaseFactory databaseFactory) {
        this(router, beforeMiddleware, afterMiddleware, databaseFactory, null, null, null, null, List.of(), DEFAULT_MAX_UPLOAD_SIZE, null, null);
    }

    public BraceHandler(Router router,
                        List<Middleware.BoundBefore> beforeMiddleware,
                        List<Middleware.BoundAfter> afterMiddleware,
                        DatabaseFactory databaseFactory,
                        String sessionSecret) {
        this(router, beforeMiddleware, afterMiddleware, databaseFactory, sessionSecret, null, null, null, List.of(), DEFAULT_MAX_UPLOAD_SIZE, null, null);
    }

    public BraceHandler(Router router,
                        List<Middleware.BoundBefore> beforeMiddleware,
                        List<Middleware.BoundAfter> afterMiddleware,
                        DatabaseFactory databaseFactory,
                        String sessionSecret,
                        Stats stats) {
        this(router, beforeMiddleware, afterMiddleware, databaseFactory, sessionSecret, null, stats, null, List.of(), DEFAULT_MAX_UPLOAD_SIZE, null, null);
    }

    public BraceHandler(Router router,
                        List<Middleware.BoundBefore> beforeMiddleware,
                        List<Middleware.BoundAfter> afterMiddleware,
                        DatabaseFactory databaseFactory,
                        String sessionSecret,
                        Stats stats,
                        ErrorStore errorStore,
                        List<StaticFileMapping> staticFileMappings) {
        this(router, beforeMiddleware, afterMiddleware, databaseFactory, sessionSecret, null, stats, errorStore, staticFileMappings, DEFAULT_MAX_UPLOAD_SIZE, null, null);
    }

    public BraceHandler(Router router,
                        List<Middleware.BoundBefore> beforeMiddleware,
                        List<Middleware.BoundAfter> afterMiddleware,
                        DatabaseFactory databaseFactory,
                        String sessionSecret,
                        Stats stats,
                        ErrorStore errorStore,
                        List<StaticFileMapping> staticFileMappings,
                        long maxUploadSize) {
        this(router, beforeMiddleware, afterMiddleware, databaseFactory, sessionSecret, null, stats, errorStore, staticFileMappings, maxUploadSize, null, null);
    }

    public BraceHandler(Router router,
                        List<Middleware.BoundBefore> beforeMiddleware,
                        List<Middleware.BoundAfter> afterMiddleware,
                        DatabaseFactory databaseFactory,
                        String sessionSecret,
                        Stats stats,
                        ErrorStore errorStore,
                        List<StaticFileMapping> staticFileMappings,
                        long maxUploadSize,
                        Storage storage) {
        this(router, beforeMiddleware, afterMiddleware, databaseFactory, sessionSecret, null, stats, errorStore, staticFileMappings, maxUploadSize, storage, null);
    }

    public BraceHandler(Router router,
                        List<Middleware.BoundBefore> beforeMiddleware,
                        List<Middleware.BoundAfter> afterMiddleware,
                        DatabaseFactory databaseFactory,
                        String sessionSecret,
                        SessionOptions sessionOptions,
                        Stats stats,
                        ErrorStore errorStore,
                        List<StaticFileMapping> staticFileMappings,
                        long maxUploadSize,
                        Storage storage,
                        TrustedProxies trustedProxies) {
        this.router = router;
        this.beforeMiddleware = beforeMiddleware;
        this.afterMiddleware = afterMiddleware;
        this.databaseFactory = databaseFactory;
        this.sessionSecret = sessionSecret;
        this.sessionOptions = sessionOptions;
        this.stats = stats;
        this.errorStore = errorStore;
        this.staticFileMappings = staticFileMappings;
        this.maxUploadSize = maxUploadSize;
        this.storage = storage;
        this.trustedProxies = trustedProxies;
        // Eagerly, not lazily on first upload: the directory's permissions have to be right before
        // any request can arrive, and a lazy guard would race two concurrent first-uploads into
        // letting Jetty create the directory itself under the ambient umask.
        prepareUploadTempDir(uploadTempDir);
        byte[] htmxBytes = null;
        try {
            var stream = BraceHandler.class.getResourceAsStream("/brace/htmx.min.js");
            if (stream != null) {
                htmxBytes = stream.readAllBytes();
                stream.close();
            }
        } catch (Exception ignored) {}
        this.htmxJs = htmxBytes;
        // Content-derived ETag computed once: changes if the bundled bytes change across a brace
        // upgrade (length + array hash), so revalidation can't return a false 304 after an upgrade.
        this.htmxEtag = htmxBytes == null ? null
            : "\"htmx-" + Long.toHexString(htmxBytes.length) + "-"
                + Integer.toHexString(java.util.Arrays.hashCode(htmxBytes)) + "\"";
        byte[] csrfBytes = null;
        try (var stream = BraceHandler.class.getResourceAsStream("/brace/csrf-htmx.js")) {
            if (stream != null) csrfBytes = stream.readAllBytes();
        } catch (Exception ignored) {}
        this.csrfHtmxJs = csrfBytes;
        this.csrfHtmxEtag = csrfBytes == null ? null
            : "\"csrf-htmx-" + Long.toHexString(csrfBytes.length) + "-"
                + Integer.toHexString(java.util.Arrays.hashCode(csrfBytes)) + "\"";
        this.devMode = "dev".equals(System.getProperty("brace.mode"));
    }

    @Override
    public boolean handle(org.eclipse.jetty.server.Request jettyRequest,
                          Response response,
                          Callback callback) throws Exception {
        // Everything the response choke point needs to finish a request, gathered before the
        // try so the catch paths see it too (H2). Neither getMethod nor getPath throws, so this
        // is safe to build eagerly.
        var exchange = new Exchange(System.nanoTime(), jettyRequest.getMethod(),
            jettyRequest.getHttpURI().getPath());
        // Hoisted above the try so the catch paths (thrown 404, 500) can persist session
        // mutations too — see the response choke point (respond / respondToError) below.
        Session session = null;
        LazySession csrfOnlySession = null;
        // Hoisted with session/csrfOnlySession so the catch paths (thrown 404, 500) resolve the
        // same Secure attribute and cookie name the try-path would have. Recomputed inside the try
        // once headers are parsed; the conservative default holds if we fail before that.
        CookieSpec cookieSpec = CookieSpec.DEFAULT;
        // Hoisted for the same reason as session/cookieSpec: the catch paths (thrown 404, 500)
        // need it to run after-middleware over their responses (M1). Null until the route is
        // matched, which is before any response can be written.
        Request braceRequest = null;
        // M13: liveness probe for container health checks and load balancers. Answered before
        // routing and middleware, so an app-wide auth guard or rate limiter can't fail it, and
        // left out of the request log, stats and analytics, which a probe every few seconds
        // would swamp. It reports only that this process is serving requests: no data, no
        // database check (a database outage shouldn't get every instance restarted).
        if (HEALTH_PATH.equals(exchange.path)
                && ("GET".equals(exchange.method) || "HEAD".equals(exchange.method))) {
            response.setStatus(200);
            response.getHeaders().put("Content-Type", "text/plain; charset=utf-8");
            response.getHeaders().put("Cache-Control", "no-store");
            response.getHeaders().put("X-Content-Type-Options", "nosniff");
            response.write(true, "HEAD".equals(exchange.method)
                ? ByteBuffer.allocate(0) : ByteBuffer.wrap(HEALTH_BODY), callback);
            return true;
        }
        try {
            String method = exchange.method;
            String path = exchange.path;

            // L9: a raw "." or ".." segment is never a route, a path-parameter value or a static
            // path. Answered before the router so no spelling of it reaches a handler (a
            // handler building a file path from a parameter would walk out of its directory, and
            // a proxy that normalizes dot segments for its own rules sees a different path than
            // Brace does). Only an exact "." / ".." segment: "..foo" and ".well-known" are fine.
            // Percent-encoded forms (%2e%2e) are not segments here and Jetty refuses them itself.
            // Decided here, so nothing below matches the path against a route or a mapping, and
            // answered once the Request exists (L9 review): thrown from here, the 404 skipped
            // after-middleware, so it alone went out without the app's security headers.
            boolean dotSegment = Router.hasDotSegment(path);

            // M3: the static mapping whose prefix covers the path, chosen once. A guarded one is
            // flagged here, before anything below can answer (a malformed query's 400, a
            // before() short-circuit, the rejection itself), so every response under it gets the
            // no-shared-cache headers in send(). Un-flagged below if a route matches instead.
            //
            // M3 final review: a dot-segment path is matched against no mapping and serves
            // nothing, but its 404 is still a response under a guarded prefix when the path, as
            // written or with its dot segments resolved, falls under one ("/docs/./report.txt",
            // "/x/../docs/report.txt"). An app-wide after(...) setting "public" made that 404
            // shared-cacheable at the guarded file's URL as a normalizing cache keys it.
            StaticFileMapping coveringMapping = dotSegment ? null : staticMappingFor(path);
            exchange.guardedStatic = dotSegment ? underGuardedMapping(path)
                : coveringMapping != null && coveringMapping.guarded();

            // Parse query parameters (raw string kept for Request.queryParams(name) multi-value access)
            String rawQuery = jettyRequest.getHttpURI().getQuery();
            Map<String, String> queryParams = parseQuery(rawQuery);

            // Extract headers into a case-insensitive map. HTTP header names are
            // case-insensitive (and arrive lowercased over HTTP/2), so lookups like
            // headers.get("Cookie") / "Content-Type" must not depend on the wire casing.
            Map<String, String> headers = headerMap(jettyRequest.getHeaders());

            // Resolve the session cookie's Secure attribute from this request (H2). Computed here,
            // before the first response can be sent, and threaded through the choke point so every
            // exit path agrees. See SessionOptions.resolveSecure for the rule.
            cookieSpec = cookieSpec(headers, peerAddress(jettyRequest));
            // M10: the name this request reads its session from, the same one it writes.
            final String sessionCookieName = cookieSpec.name();

            // Match route first. Static files and 404s must not pay request-body or
            // multipart-parsing cost. (This also keeps an unmatched POST with a large multipart
            // body from being fully parsed into memory before the 404.)
            RouteMatch match = dotSegment ? null : router.match(method, path);
            // The choke point keys stats on the matched ROUTE PATTERN, not the concrete URL (H1).
            exchange.match = match;
            // A route wins over a mapping for the same path, and carries its own access; how its
            // responses are cached is the app's choice.
            StaticFileMapping staticMapping = match == null ? coveringMapping : null;
            if (match != null) {
                exchange.guardedStatic = false;
            } else if (exchange.guardedStatic) {
                exchange.noMatchKey = STATIC_ROUTE_KEY;
            }

            // L1: the router serves "/users/" from the "/users" route (no compiled pattern ends in
            // a slash, so a match on such a path is always that fallback). From here on the request
            // IS its canonical path, so before/after middleware patterns and req.path() checks in
            // guards see the path the router matched. Without this, "/admin/" would reach the
            // "/admin" handler while skipping a guard registered for exactly "/admin".
            if (match != null && path.length() > 1 && path.endsWith("/")) {
                path = Router.stripTrailingSlashes(path);
            }

            // M2: the body is *supplied* here, not read. Buffering it before the before-middleware
            // loops put the cost ahead of the layer that exists to shed it — a rate limiter or auth
            // guard could not reject a request until up to maxUploadSize had already been read into
            // the heap, on virtual threads with no pool bounding in-flight concurrency. The supplier
            // runs on first access to body/form/files: either a middleware that genuinely needs the
            // body (a webhook signature guard) or the forced resolution below, once the guards have
            // had their say.
            java.util.function.Supplier<Request.BodyContent> bodySource =
                match == null ? () -> new Request.BodyContent("", Map.of())
                              : () -> readRequestBody(jettyRequest, headers);

            // Extract remote address from socket
            String remoteAddr = peerAddress(jettyRequest);
            warnIfProxyNotTrusted(headers, remoteAddr);

            // Build Brace Request (path params come from match, or empty if no match)
            Map<String, String> pathParams = match != null ? match.pathParams() : Map.of();
            braceRequest = new Request(method, path, pathParams, queryParams, headers, bodySource, remoteAddr, trustedProxies);
            braceRequest.setRawQuery(rawQuery);
            // L4 review F6: a page-cached handler's undeclared reads are reported in dev mode and
            // tests, the same switch as the query-taint check.
            braceRequest.setStrictInputChecks(strictQueryChecks);
            if (match != null) {
                braceRequest.setRoute(match.route()); // the page cache keys on it (L4)
            }
            if (trustedProxies != null) {
                // L3: req.ip() needs every line of the forwarding header, not the last one.
                braceRequest.setForwardingChain(
                    joinedFieldValues(jettyRequest.getHeaders(), trustedProxies.clientIpHeader()));
            }
            if (storage != null) {
                braceRequest.setStorage(storage);
            }

            // L9: the dot-segment 404. No middleware, guard or handler runs for the request;
            // the catch below sends it through after-middleware like any thrown 404.
            if (dotSegment) throw new NotFoundException();

            // Run before middleware
            for (var before : beforeMiddleware) {
                Result earlyResult = before.apply(braceRequest);
                if (earlyResult != null) {
                    respond(braceRequest, earlyResult, response, callback, session, csrfOnlySession, cookieSpec, exchange);
                    return true;
                }
            }

            // H1: the matched route's access requirements, resolved once at start() — the app
            // default (unless the route is public), its groups', its own. After plain before() so
            // a rate limiter still sheds load first; before the body is read and CSRF is checked,
            // so an unauthenticated request never gets its body buffered. Bound to the Route
            // object, not to a path pattern, so trailing-slash, encoded and HEAD variants of a
            // guarded route are guarded the same way. A session-reading requirement builds the
            // session here, and it is the same instance session-aware middleware and the handler
            // get (the identity invariant below).
            //
            // M3 (2026-11): with no route matched, the static mapping whose prefix covers the path
            // is inside the same model. Its requirements are bound to the mapping object and run
            // here, at the route position, before the path is decoded or the filesystem touched:
            // every spelling that can reach the mapping's files goes through them, and a rejection
            // is the same response whether or not the file exists and whatever the method (the
            // 405 for a method a mapping doesn't serve comes after, below). The bundled /__brace
            // assets are not mappings and stay public.
            List<Access> requirements = match != null ? match.route().access()
                : staticMapping != null ? staticMapping.access() : List.of();
            for (var access : requirements) {
                if (access.usesSession() && session == null) {
                    session = buildSession(headers, sessionCookieName);
                }
                Result rejected = access.check(braceRequest, access.usesSession() ? session : null);
                if (rejected != null) {
                    // A rejection (route or mapping) is per-caller: send() makes it no-store.
                    exchange.accessRejected = true;
                    respond(braceRequest, rejected, response, callback, session, csrfOnlySession, cookieSpec, exchange);
                    return true;
                }
            }

            // Run session-aware before middleware (after all plain before middleware).
            // The Session built here is the SAME instance later handed to the handler —
            // that identity is the contract: a middleware mutation (login touch, flash)
            // persists through the normal cookie write-back, and the handler never sees
            // a different session than its guard did.
            if (!beforeSessionMiddleware.isEmpty()) {
                for (var before : beforeSessionMiddleware) {
                    if (!before.matches(path)) continue;
                    if (session == null) {
                        session = buildSession(headers, sessionCookieName);
                    }
                    Result earlyResult = before.handler().handle(braceRequest, session);
                    if (earlyResult != null) {
                        // A short-circuiting guard may have mutated the session (e.g. a
                        // flash message before redirecting to login) — persisted by the
                        // write-back choke point.
                        respond(braceRequest, earlyResult, response, callback, session, csrfOnlySession, cookieSpec, exchange);
                        return true;
                    }
                }
            }

            // Check static file mappings if no route matched. A pass-through
            // session-aware middleware may have mutated the session above (login touch,
            // counters) — the write-back contract holds on these paths too via the
            // choke point, instead of silently dropping the mutation.
            if (match == null) {
                if (staticMapping != null || isBundledAsset(path)) {
                    // M3 review: no route matched this METHOD, but the path may still be a
                    // route's (GET /docs/payroll.pdf with its own access, requested as POST). A
                    // mapping never serves a path some route pattern matches: the route decides
                    // who gets that file, and falling through here served it to anyone who
                    // passed the mapping's weaker access by changing the method. The mapping's
                    // access has already run, so an anonymous caller got its uniform rejection
                    // and learns nothing from the 405.
                    //
                    // M3 final review: a WebSocket route owns its path the same way (a plain,
                    // non-upgrade GET of it used to be served the mapping's file), and the 405's
                    // Allow header names the owning routes' methods, which is information about
                    // routes the caller may not be allowed to see. So each route that owns the
                    // path runs its own access first: a caller it refuses gets that rejection,
                    // exactly as if the route had matched, and only a caller every owner admits
                    // is told which methods exist.
                    List<Route> owners = staticMapping != null ? routesOwning(path) : List.of();
                    for (Route owner : owners) {
                        for (var access : owner.access()) {
                            if (access.usesSession() && session == null) {
                                session = buildSession(headers, sessionCookieName);
                            }
                            Result rejected = access.check(braceRequest, access.usesSession() ? session : null);
                            if (rejected != null) {
                                exchange.accessRejected = true;
                                exchange.noMatchKey = STATIC_ROUTE_KEY;
                                respond(braceRequest, rejected, response, callback, session, csrfOnlySession, cookieSpec, exchange);
                                return true;
                            }
                        }
                    }
                    // And a mapping (or a bundled asset) serves GET and HEAD, nothing else.
                    boolean readMethod = "GET".equals(method) || "HEAD".equals(method);
                    if (!owners.isEmpty() || !readMethod) {
                        exchange.noMatchKey = STATIC_ROUTE_KEY;
                        var routeMethods = new java.util.LinkedHashSet<String>();
                        boolean socketOwned = false;
                        for (Route owner : owners) {
                            if (owner.method().equals("WS")) {
                                socketOwned = true;
                                routeMethods.add("GET");
                            } else {
                                routeMethods.add(owner.method());
                                if (owner.method().equals("GET")) routeMethods.add("HEAD");
                            }
                        }
                        Result refused;
                        if (socketOwned && readMethod) {
                            // The path is a socket: a plain request for it is asked to upgrade,
                            // whatever other methods' routes share the path (verification fix:
                            // a POST route there made this a 405 naming GET in Allow).
                            refused = Result.error(426, "Upgrade Required").header("Upgrade", "websocket");
                        } else {
                            refused = Result.error(405, "Method Not Allowed")
                                .header("Allow", routeMethods.isEmpty() ? "GET, HEAD" : String.join(", ", routeMethods));
                        }
                        respond(braceRequest, refused, response, callback, session, csrfOnlySession, cookieSpec, exchange);
                        return true;
                    }
                }
                Result staticResult = serveStaticFile(braceRequest, staticMapping);
                if (staticResult != null) {
                    // The file itself (or its 304): send() marks it "private, no-cache" under a
                    // guarded mapping; every other response there is "no-store".
                    exchange.staticServed = staticResult.status() == 200 || staticResult.status() == 304;
                    exchange.noMatchKey = STATIC_ROUTE_KEY;
                    respond(braceRequest, staticResult, response, callback, session, csrfOnlySession, cookieSpec, exchange);
                    return true;
                }
                Result notFoundResult = noRouteFound(method, path);
                respond(braceRequest, notFoundResult, response, callback, session, csrfOnlySession, cookieSpec, exchange);
                return true;
            }

            // M2: guards have run and none rejected the request, so the body is now worth reading.
            // Forcing it here (rather than leaving it to the first handler access) keeps the 413 at
            // the same point in the lifecycle it has always occupied — ahead of CSRF extraction and
            // the handler — so nothing downstream sees a half-set-up request. An over-limit body
            // throws to the PayloadTooLargeException catch below, which owns every 413 regardless of
            // who triggered the read.
            // M2: refuse a cross-site mutating request on a CSRF-protected route, whether or not the
            // app uses Brace sessions. With sessions it backs up the token check; without them (an
            // app with its own auth cookie) it is the only CSRF defence. Before the body is read, so
            // a forged request costs nothing. .csrf(false) routes (bearer-token APIs, deliberate
            // cross-site callbacks) are exempt.
            if (match.route().csrfRequired() && isMutating(method) && isCrossSite(headers, remoteAddr)) {
                respond(braceRequest, Result.json(java.util.Map.of("error", "cross_site_request"), 403),
                    response, callback, session, csrfOnlySession, cookieSpec, exchange);
                return true;
            }

            braceRequest.resolveBody();

            // Build the invoker
            Invoker invoker;
            if (match.route().invoker() != null) {
                invoker = match.route().invoker();
            } else {
                Handler handler = (Handler) match.route().handler();
                invoker = Invoker.fromFunction(handler);
            }

            // Build session if needed — reusing the instance a session-aware before
            // middleware already built (identity invariant; see above).
            if (session == null && invoker.needsSession()) {
                session = buildSession(headers, sessionCookieName);
            }

            // M5c: when the handler doesn't take a Session, a local csrfOnlySession holds the
            // CSRF token and the flash it renders. H5: it is decrypted on first use, and the CSRF
            // check, the token mint and the flash source below all share that one decrypt. A
            // mutating request used to decrypt the cookie twice (check, then token setup), and
            // every matched route decrypted it at least once — including .csrf(false) API routes
            // that never look at the session. It must never shadow a real handler session: it
            // exists only when session == null.
            if (sessionSecret != null && session == null) {
                csrfOnlySession = new LazySession(headers, sessionCookieName);
            }

            // CSRF validation for routes that require it when sessions are enabled.
            // M5a: PATCH is mutating — added alongside POST/PUT/DELETE.
            if (sessionSecret != null && match.route().csrfRequired()) {
                if (isMutating(method)) {
                    Session csrfSession = session != null ? session : csrfOnlySession.get();
                    // One body parser: _csrf extraction sees the same decoded, last-wins
                    // view of the form body as FormBinder (it used to be a third divergent
                    // pair parser — raw-key compare, first-match-wins, swallowed decode
                    // failures). Only form bodies are parsed: for JSON and other content
                    // types the token rides the X-CSRF-Token header, and parsing an
                    // arbitrary body as pairs risks URL-decode failures.
                    String submittedToken = braceRequest.isFormPost() || braceRequest.isMultipart()
                        ? braceRequest.formParam("_csrf") : null;
                    if (submittedToken == null) {
                        submittedToken = headers.get("X-CSRF-Token");
                    }
                    if (!Csrf.validateToken(csrfSession, submittedToken)) {
                        // Choke point persists guard mutations on the 403 too.
                        respond(braceRequest, Result.json(java.util.Map.of("error", "csrf_required"), 403),
                            response, callback, session, csrfOnlySession, cookieSpec, exchange);
                        return true;
                    }
                }
            }

            // Expose the CSRF token to templates. The choke point persists the session holding it
            // whenever it ends up modified — a freshly minted token (otherwise the rendered token
            // is orphaned and every subsequent POST 403s) or a render-time flash consumption.
            final Session handlerSession = session;
            final LazySession lazySession = csrfOnlySession;
            if (sessionSecret != null) {
                // Lazy token mint (H5): ensureToken used to run eagerly here on every matched
                // request, minting a token — and forcing a Set-Cookie below — even for responses
                // that never render a form (JSON, redirects). The supplier mints the token and
                // hands back its session only when something consumes it: View.of() putting
                // csrfField/csrfToken into a template, or a handler calling View.getCsrfField().
                // ensureToken is idempotent, and
                // the consumption marks the session modified so the write-back choke point persists
                // it (the M5c invariant — otherwise the rendered token is orphaned and POSTs 403).
                View.setCsrfSession(() -> {
                    Session tokenSession = handlerSession != null ? handlerSession : lazySession.get();
                    Csrf.ensureToken(tokenSession);
                    return tokenSession;
                });
            }

            // Flash is consumed lazily at View render time, whatever the handler's
            // signature — a redirect-after-POST landing on a DbHandler or plain-Handler
            // page renders flash too, and so does a .csrf(false) route (R1), which is why the
            // csrfOnlySession exists on those routes at all. The source consumes only
            // cookie-borne entries (an in-flight guard flash stays pending for the next
            // request) and marks the session modified, which the write-back choke point picks up.
            if (handlerSession != null || lazySession != null) {
                View.setFlashSource(() -> {
                    Session flashSession = handlerSession != null ? handlerSession : lazySession.get();
                    flashSession.consumeFlash();
                    return flashSession.flashData();
                });
            }

            // Invoke with per-request database lifecycle if needed
            Result result;
            try {
                if (invoker.needsDatabase() && databaseFactory != null) {
                    var db = new Database(databaseFactory.openSession());
                    exchange.db = db;
                    try {
                        db.checkQueriesAgainst(braceRequest, strictQueryChecks);
                        if (invoker.needsReadOnlyDatabase()) {
                            result = invoker.invoke(braceRequest, db, session);
                        } else {
                            db.beginTransaction();
                            result = invoker.invoke(braceRequest, db, session);
                            db.commitTransaction();
                            warnIfReadMethodWrote(exchange, db);
                        }
                    } catch (Exception e) {
                        if (!invoker.needsReadOnlyDatabase()) {
                            db.rollbackTransaction();
                        }
                        throw e;
                    } finally {
                        db.close();
                    }
                } else {
                    result = invoker.invoke(braceRequest, null, session);
                }
            } finally {
                View.clearCsrfSession();
                View.clearFlash();
            }

            // After-middleware runs inside respond() now (M1), so it covers every response
            // leaving handle() rather than only this path. It still runs before the session cookie
            // is attached, so a middleware returning a brand-new Result instance cannot silently
            // discard the cookie (M6).
            //
            // One precedence nuance did change: the htmx Vary below used to be written *after* the
            // middleware chain and therefore won; it is now written before. It is appended to the
            // handler's own Vary (M3 below), but an after-middleware that *sets* Vary still replaces
            // the whole value, so such a middleware should append to result.header("Vary") instead.

            // Add Vary header for htmx requests (caching correctness). M3: APPEND — Vary is a
            // list header, and overwriting it dropped whatever dimension the handler or an
            // after-middleware declared (Accept-Encoding, Accept-Language), leaving a shared
            // cache varying on the wrong axis and serving the wrong variant.
            if ("true".equals(braceRequest.header("HX-Request"))) {
                result.header("Vary", appendVary(result.header("Vary")));
            }

            // Session cookies (handler session + M5c CSRF-only session) are attached to the
            // surviving Result by the write-back choke point.
            //
            // The choke point records an event stream when it opens and every other response
            // once it is written; see send().
            respond(braceRequest, result, response, callback, session, csrfOnlySession, cookieSpec, exchange);
            return true;

        } catch (PayloadTooLargeException e) {
            // Owns every 413, wherever the body read was triggered from. A before-middleware that
            // reads the body itself (a webhook signature guard) throws from *inside* the guard
            // loop, which the narrower catch around the forced resolution never saw: the request
            // fell through to the generic handler below and became a 500 that also recorded a
            // framework error — so an unauthenticated client could flood the error store and the
            // regression notifier just by POSTing oversized bodies. Deliberately records no error:
            // an over-limit body is a client mistake, not an application fault.
            respondToError(braceRequest, Result.error(413, "Payload Too Large"),
                response, callback, session, csrfOnlySession, cookieSpec, exchange);
            return true;
        } catch (NotFoundException e) {
            respondToError(braceRequest, Result.notFound(), response, callback, session, csrfOnlySession, cookieSpec, exchange);
            return true;
        } catch (MalformedRequestException e) {
            // A query string or form body with a bad percent-escape, wherever it was parsed.
            // Like the 413, a client mistake: no error recorded, so it can't flood the error
            // store or the regression notifier.
            respondToError(braceRequest, Result.error(400, "Bad Request"),
                response, callback, session, csrfOnlySession, cookieSpec, exchange);
            return true;
        } catch (Exception e) {
            // Recording the failure must never cost the response. A throw in here used to skip
            // everything after it, respondToError included (the redactor's, on ?x=jdbc:_x://h:
            // no http.error line, nothing in the stats or the error store, a bare Jetty 500), so
            // a client that could cause a 500 could also hide it. Now the exception's message and
            // trace are read once, guarded (a getMessage() that throws takes printStackTrace and
            // the logger with it), each sink runs in its own try, and whatever still escapes is
            // caught around the lot.
            try {
                recordFailure(jettyRequest, exchange, e);
            } catch (RuntimeException recording) {
                recordingFailed("request", recording);
            }
            // Guard/middleware session mutations persist on the 500 too — the DB rollback
            // is orthogonal to middleware session touches.
            respondToError(braceRequest, Result.error(500, "Internal Server Error"),
                response, callback, session, csrfOnlySession, cookieSpec, exchange);
            return true;
        } finally {
            // Every exit from handle() releases the temp files this request's uploads spilled to —
            // including the ones that never reached a handler (413, CSRF 403, thrown 404/500) and
            // the ones that threw halfway through. A missed path here is not a leak of one file,
            // it is an unbounded disk fill that any client can drive.
            //
            // A streaming response is the one case this must NOT do: its bytes are still being
            // written when handle() returns, so send() takes ownership of the cleanup and the
            // call below finds nothing left to release.
            if (braceRequest != null) braceRequest.releaseUploads();
        }
    }

    /**
     * Record an exception that escaped a handler in the in-memory stats (served on
     * {@code /ops/status}), the {@code http.error} log line and the error store. A failure in one
     * sink costs that record only, not the others.
     */
    private void recordFailure(org.eclipse.jetty.server.Request jettyRequest, Exchange exchange, Exception e) {
        String errorType = e.getClass().getSimpleName();
        String errorMethod = jettyRequest.getMethod();
        String errorPath = jettyRequest.getHttpURI().getPath();
        String errorQuery = jettyRequest.getHttpURI().getQuery();
        // Redact high-entropy path segments (reset tokens, invite tokens, etc.) so they
        // are not persisted in the error store or surfaced on /ops/errors.
        String redactedPath = Redactor.redactPath(errorPath);
        // An error kind is (type, route PATTERN), like the stats keys (H1): keyed by the
        // concrete path, every /users/{id} a client tried was a new kind and a new regression
        // notification. The concrete (redacted) path is still in requestInfo below.
        // The method is folded to a fixed list (methodKey): it is the client's to choose, and an
        // unmatched request can reach here through a throwing global before-middleware.
        // requestInfo keeps the method as sent.
        String routeInfo = methodKey(errorMethod) + " " + routeKey(exchange.match);
        // Redact query params before the request detail is stored in the error record and
        // served over /ops/errors: by decoded name (?token=…, ?%74oken=…, ?code=…) and by
        // value shape (a JWT or 32-char token under any name; M6).
        String requestInfo = errorMethod + " " + redactedPath
            + (errorQuery != null ? "?" + Redactor.redactQuery(errorQuery) : "");
        String rawMessage;
        try {
            rawMessage = e.getMessage();
        } catch (RuntimeException ex) {
            rawMessage = "[exception message unavailable]";
        }
        String stackTrace;
        try {
            stackTrace = stackTraceToString(e);
        } catch (RuntimeException ex) {
            stackTrace = framesOnly(e, rawMessage);
        }
        int qc = exchange.db != null ? exchange.db.queryCount() : 0;
        long qu = exchange.db != null ? exchange.db.queryDurationUs() : 0;
        if (stats != null) {
            try {
                stats.recordError(errorType, rawMessage, routeInfo, stackTrace, requestInfo, "");
            } catch (RuntimeException ex) {
                recordingFailed("stats", ex);
            }
            try {
                Log.error(errorMethod, errorPath, e, rawMessage);
                // http.error already carries this request, with the exception and app frame.
                // Suppress the choke point's http.request line so a 500 stays one log entry;
                // the stats side still records (that is the whole point of H2).
                exchange.logged = true;
            } catch (RuntimeException ex) {
                recordingFailed("log", ex);
            }
        }
        if (errorStore != null) {
            try {
                // Redact the exception message: name-based pass (via Redactor.isSensitive on
                // tokens that look like key=value) is not applicable here, so we run the
                // value-shaped pass to strip embedded bearer tokens, SQL literals, etc.
                String errorMessage = Redactor.redactMessage(rawMessage);
                // Instant-of-failure context: how much DB work ran before the throw, and the
                // redacted request headers. record() only merges into the in-memory buffer (the
                // flusher persists it), so it runs here, before the 500 is sent: once a client sees
                // the response, the error is buffered and a flush() will persist it.
                String queriesBefore = "{\"count\":" + qc + ",\"durationMs\":" + (Math.round(qu / 100.0) / 10.0) + "}";
                String requestHeaders = captureRedactedHeaders(jettyRequest);
                errorStore.record(
                    errorType, errorMessage, routeInfo, stackTrace, requestInfo, queriesBefore, requestHeaders);
            } catch (RuntimeException ex) {
                recordingFailed("error store", ex);
            }
        }
    }

    /** A trace built from the frames alone, for an exception whose {@code printStackTrace} throws. */
    private static String framesOnly(Throwable t, String message) {
        var sb = new StringBuilder(t.getClass().getName()).append(": ").append(message).append('\n');
        try {
            for (StackTraceElement frame : t.getStackTrace()) sb.append("\tat ").append(frame).append('\n');
        } catch (RuntimeException ex) {
            // the header line alone
        }
        return sb.toString();
    }

    /**
     * Last resort when recording a request error itself throws. Straight to stderr (the logger may
     * be what failed) and by class name only: the message would be unredacted text.
     */
    private static void recordingFailed(String sink, RuntimeException ex) {
        System.err.println("Brace: could not record a request error (" + sink + "): " + ex.getClass().getName());
    }

    /**
     * Stats key for a request: the matched route's PATTERN, or {@link #UNMATCHED_ROUTE_KEY} when
     * nothing matched (H1).
     *
     * <p>The concrete URL must never become a stats key. {@code Stats.routes} is a cumulative map
     * that is never reset, so keying it by path leaks one entry — plus two {@code LongAdder}s — per
     * distinct URL ever requested, for the life of the process. With ids in the path that is
     * unbounded in the app's own data; on the unmatched path it is unbounded in whatever an
     * attacker types, since every {@code /<random>} 404 would mint a permanent key. Patterns are
     * code-site literals, so the map stays bounded by the route table.
     *
     * <p>This is also why patterns skip the {@code Redactor.redactPath} pass that
     * {@code Stats.recordRequest} applies to raw paths: a pattern carries no user data, and
     * redacting it would rewrite {@code /reset/{token}} into a key that no longer matches what the
     * route table shows.
     */
    private static String routeKey(RouteMatch match) {
        return match != null ? match.route().pattern() : UNMATCHED_ROUTE_KEY;
    }

    /** Key for any request method outside {@link #methodKey}'s fixed list. */
    static final String OTHER_METHOD = "OTHER";

    /**
     * The request method as it may appear in a stats key or an error kind: one of the nine
     * standard methods, or {@link #OTHER_METHOD} (security review 2026-11, second review of M5).
     *
     * <p>The method is the client's to choose and Jetty passes any token through, so it is as
     * unbounded as the path is. Keyed raw, {@code ZZ0 /x}, {@code ZZ1 /x}, ... each minted a
     * permanent entry in the never-reset stats map, and, where a 500 can be had without matching
     * a route (a throwing global before-middleware), a new error kind and a new regression
     * notification per request. Routes are only ever registered under GET, POST, PUT and DELETE
     * (HEAD is answered by the GET route), so nothing a route can match is folded. The request
     * log and an error record's request detail keep the method as it was sent.
     */
    static String methodKey(String method) {
        if (method == null) return OTHER_METHOD;
        return switch (method) {
            case "GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE", "CONNECT" -> method;
            default -> OTHER_METHOD;
        };
    }

    /** Stats bucket for requests that matched no route — see {@link #routeKey}. */
    static final String UNMATCHED_ROUTE_KEY = Stats.UNMATCHED_ROUTE;

    /**
     * Stats bucket for requests served from a {@code staticFiles} mapping (or the bundled htmx
     * asset). Separate from {@link #UNMATCHED_ROUTE_KEY} so asset traffic doesn't inflate the
     * 404 bucket, and constant for the same reason patterns are: the URL is client-supplied, so
     * one key per requested filename would be unbounded on the miss path.
     */
    static final String STATIC_ROUTE_KEY = Stats.STATIC_ROUTE;

    /** A file bundled at {@code /brace/<name>} in the jar, served from memory with a content-derived ETag. */
    private record BundledAsset(byte[] bytes, String etag, String contentType) {
        static BundledAsset load(String name, String contentType) {
            try (var stream = BraceHandler.class.getResourceAsStream("/brace/" + name)) {
                if (stream == null) throw new IllegalStateException("bundled resource /brace/" + name + " is missing");
                byte[] bytes = stream.readAllBytes();
                String etag = "\"" + name + "-" + Long.toHexString(bytes.length) + "-"
                    + Integer.toHexString(java.util.Arrays.hashCode(bytes)) + "\"";
                return new BundledAsset(bytes, etag, contentType);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
    }

    /**
     * Per-request state the response choke point needs to finish a request (H2): when it
     * started, what was asked for, which route answered, and how much database work it did.
     * Built once per request in {@link #handle} before the try, so the catch paths share it.
     */
    private static final class Exchange {
        final long startNanos;
        final String method;
        final String path;
        RouteMatch match;
        Database db;
        /** Stats bucket when no route matched — {@link #STATIC_ROUTE_KEY} for a served file. */
        String noMatchKey = UNMATCHED_ROUTE_KEY;
        /** M3: the request is under a static mapping with access requirements; see {@link #send}. */
        boolean guardedStatic;
        /** A mapping's file (200, or its 304) is the response; with {@link #guardedStatic}, see {@link #send}. */
        boolean staticServed;
        /** An access requirement, a route's or a mapping's, rejected the request; see {@link #send}. */
        boolean accessRejected;
        /** Set once the response is recorded, so a second choke-point pass cannot double-count. */
        boolean recorded;
        /** Set when this request was already logged another way (the 500 path's http.error). */
        boolean logged;

        Exchange(long startNanos, String method, String path) {
            this.startNanos = startNanos;
            this.method = method;
            this.path = path;
        }
    }

    /**
     * The M5c csrfOnlySession, decrypted from the cookie on first {@link #get} (H5). The CSRF
     * check, the token mint and the flash source share the one instance, so a request decrypts
     * the cookie at most once, and not at all when none of them runs. Request-scoped and used
     * from the request thread only.
     */
    private final class LazySession {
        private final Map<String, String> headers;
        private final String cookieName;
        private Session session;

        LazySession(Map<String, String> headers, String cookieName) {
            this.headers = headers;
            this.cookieName = cookieName;
        }

        Session get() {
            if (session == null) session = buildSession(headers, cookieName);
            return session;
        }

        /** The session if something resolved it, else null: an unread session has nothing to persist. */
        Session peek() {
            return session;
        }
    }

    /**
     * Record one finished request into {@link Stats} and the structured log.
     *
     * <p>Stats are keyed by route pattern ({@link #routeKey}); the log deliberately keeps the
     * CONCRETE (redacted) path. They serve different purposes: the routes table is a bounded
     * per-route latency aggregate, while the log is an unbounded stream where the actual URL is
     * the entire diagnostic value — knowing that {@code GET /users/{id}} 404'd is useless without
     * knowing which id.
     */
    private void recordAndLog(Exchange exchange, int status) {
        if (stats == null || exchange.recorded) return;
        exchange.recorded = true;
        long durationUs = (System.nanoTime() - exchange.startNanos) / 1000;
        // db may be null (no route matched) or closed (query stats still readable)
        int qc = exchange.db != null ? exchange.db.queryCount() : 0;
        long qu = exchange.db != null ? exchange.db.queryDurationUs() : 0;
        String key = exchange.match != null ? routeKey(exchange.match) : exchange.noMatchKey;
        // methodKey: a made-up method must not mint a permanent stats key. The log keeps it as sent.
        stats.recordRequestPattern(methodKey(exchange.method), key, status, durationUs, qc, qu);
        if (!exchange.logged) {
            Log.request(exchange.method, exchange.path, status, durationUs, qc, qu);
        }
    }

    /*
     * Response choke point. Every response leaving handle() goes through exactly one of
     * respond() or respondToError(), and both end in send(). Between them they guarantee three
     * things on every exit path — early short-circuits, static files, 404s, CSRF 403s, 413s and
     * 500s included:
     *
     *   - after-middleware runs (M1). It used to run only on the handler path, so an app that
     *     added SecurityHeaders.defaults() got no X-Frame-Options / Referrer-Policy / CSP on
     *     exactly the responses that most need them. It runs before the session cookie is
     *     attached, so a middleware returning a brand-new Result cannot discard the cookie (M6).
     *   - a session mutated by a guard or handler is persisted (see send()).
     *   - the request is recorded in Stats and the request log (H2, see send()).
     *
     * The two entry points differ only in what a throwing after-middleware does.
     */

    /**
     * Send a normal response: after-middleware runs strictly, so an exception from it propagates
     * to {@link #handle}'s catch blocks and becomes a 500 like any other application fault.
     */
    private void respond(Request req, Result result, Response response, Callback callback,
                         Session session, LazySession csrfOnlySession, CookieSpec cookieSpec,
                         Exchange exchange) {
        // Narrow to the requested byte range before the after-middleware chain, so the 206 or 416
        // that actually goes out is the response security headers and the like are applied to.
        if (result instanceof StreamResult streamResult) {
            result = applyRange(req, streamResult);
        }
        for (var after : afterMiddleware) {
            result = after.apply(req, result);
        }
        // M12: render a deferred View body now — after the handler's transaction committed and its
        // connection was released (a slow render no longer holds one), and before send() puts the
        // status and headers on the Jetty response. Left to the lazy rawBytes() read inside
        // writeToWire, a template that throws fails after the handler's headers and cookies are
        // already on the response, so the 500 carries them and the request is recorded as a 200.
        // Thrown from here, it reaches handle()'s 500 path like any handler fault and is recorded
        // once. After the middleware chain, so a Result it substitutes is rendered too; a no-op for
        // plain Results. Streamed bodies and event streams stay lazy by design.
        if (!result.isStreaming()) {
            result.materialize();
        }
        send(req, result, response, callback, session, csrfOnlySession, cookieSpec, exchange);
    }

    /**
     * Narrows a streaming response to the client's requested byte range, or leaves it whole.
     *
     * <p>Only file-backed streams can be ranged — seeking is the whole mechanism, and a one-shot
     * InputStream or a generated writer cannot be seeked. Those keep serving 200s regardless of
     * what the client asks for, which is why {@code Accept-Ranges} is only set by
     * {@link Result#file}.
     */
    private Result applyRange(Request req, StreamResult result) {
        if (result.status() != 200) return result;
        if (!(result.streamBody() instanceof StreamResult.FileBody file)) return result;
        String header = req.header("Range");
        if (header == null) return result;
        // If-Range: only honour the range when the client's copy still matches, otherwise it would
        // splice new bytes into a stale download.
        String ifRange = req.header("If-Range");
        if (ifRange != null) {
            String etag = result.header("ETag");
            if (etag == null || !stripWeakPrefix(ifRange.strip()).equals(stripWeakPrefix(etag))) {
                return result;
            }
        }

        long total = file.length() >= 0 ? file.length() : result.totalLength();
        ByteRange range = ByteRange.parse(header, total);
        if (range == ByteRange.UNSUPPORTED) return result;
        if (range == ByteRange.UNSATISFIABLE) {
            return Result.error(416, "Range Not Satisfiable")
                .header("Content-Range", "bytes */" + total)
                .header("Accept-Ranges", "bytes");
        }

        var ranged = new StreamResult(206, result.contentType(),
            new StreamResult.FileBody(file.path(), file.offset() + range.first(), range.length()),
            range.length());
        // Carry the original's headers (ETag, Cache-Control, nosniff, ...), minus the full-body
        // Content-Length, which the constructor has already replaced with the range's length.
        result.headers().forEach((name, value) -> {
            if (!name.equalsIgnoreCase("Content-Length")) ranged.header(name, value);
        });
        result.setCookies().forEach(cookie -> ranged.header("Set-Cookie", cookie));
        ranged.untrusted = result.untrusted;
        return ranged.header("Content-Range",
            "bytes " + range.first() + "-" + range.last() + "/" + total);
    }

    /**
     * Send an error response (404, 413, 500): after-middleware runs, but a failure in it is logged
     * and skipped rather than propagated. We are already answering with an error — a broken
     * decorator must not replace that status with a 500 (or, from a catch block, escape
     * {@code handle()} altogether), and the middleware that did succeed keeps its headers.
     * {@code req} is null only if the failure happened before the request was built, in which
     * case there is nothing to run the chain against.
     */
    private void respondToError(Request req, Result result, Response response, Callback callback,
                                Session session, LazySession csrfOnlySession, CookieSpec cookieSpec,
                                Exchange exchange) {
        if (req != null) {
            for (var after : afterMiddleware) {
                try {
                    result = after.apply(req, result);
                } catch (Exception e) {
                    Log.warn("after-middleware threw while decorating an error response: " + Redactor.redactMessage(e.toString()));
                }
            }
        }
        send(req, result, response, callback, session, csrfOnlySession, cookieSpec, exchange);
    }

    /**
     * Attach the session cookie(s) and write the response. {@code session} is the handler/guard
     * session; {@code csrfOnlySession} is the M5c local session (non-null only when the handler
     * had no Session param) — never both non-null. Attachment is a no-op for unmodified sessions,
     * and for a csrfOnlySession nothing ever decrypted (H5).
     * Only {@link #respond} and {@link #respondToError} call this; nothing else may, or it would
     * skip after-middleware.
     */
    private void send(Request req, Result result, Response response, Callback callback,
                      Session session, LazySession csrfOnlySession, CookieSpec cookieSpec,
                      Exchange exchange) {
        // M6: the framework's /ops routes get their own Content-Security-Policy, set here, after
        // the app's after-middleware, so it replaces whatever policy the app sets (or doesn't).
        // The ops pages are known content that runs under the strict policy; an app policy that
        // is laxer ('unsafe-inline') would weaken them, and a different one could break them.
        if (exchange.match != null && exchange.match.route().isFramework()) {
            OpsHandler.applySecurityHeaders(result);
        }
        // M3: nothing under an access-guarded static mapping may be stored by a shared cache, and
        // neither may an access rejection anywhere (a cached login redirect is served to
        // logged-in users). Here, after after-middleware, so an app-wide after(...) can't undo
        // it. Rewriting "public" to "private" was not enough: "s-maxage", a bare "max-age" on a
        // cookie-authenticated response, Expires and the CDN-specific headers all make a
        // response storable without that word. So every caching header is dropped, in any
        // letter case, and one Cache-Control is set: the file (200, 206, 304) may be kept by the
        // browser and revalidated through the guard; anything else is not stored at all.
        if (exchange.guardedStatic || exchange.accessRejected) {
            int status = result.status();
            boolean file = exchange.staticServed && !exchange.accessRejected
                && (status == 200 || status == 206 || status == 304);
            result.headers().keySet().removeIf(SHARED_CACHE_HEADERS::contains);
            result.header("Cache-Control", file ? "private, no-cache" : "no-store");
        }
        if (exchange.accessRejected) {
            // Access.session answers a page, a JSON client and htmx differently. no-store already
            // keeps the rejection out of caches; Vary covers one that stores it regardless.
            result.header("Vary", mergeVary(result.header("Vary"), "Accept, HX-Request"));
        }
        attachSessionCookie(result, session, cookieSpec);
        attachSessionCookie(result, csrfOnlySession != null ? csrfOnlySession.peek() : null, cookieSpec);
        // After the cookie: a response that carries one has had "public" rewritten already.
        if (!exchange.accessRejected) warnIfGuardedRouteSentPublic(exchange, result);
        // H2: recording lives here, not at the call sites, because this is the ONE place every
        // response passes through. Recording per-site meant only three of the exits were
        // covered, so rate-limiter 429s, CSRF 403s, 413s, static files and unmatched 404s never
        // reached /ops/status or the request log at all — the exact signals an incident needs.
        // It runs after the after-middleware chain, so the recorded status is the one sent.
        //
        // When it runs depends on the body. An event stream is recorded BEFORE the write:
        // writeToWire runs it for as long as the client stays, and an hours-long "request" would
        // swamp the latency figures, so its duration is the time to open the stream. Everything
        // else is recorded AFTER writeToWire returns, so a generated body's (WriterBody's)
        // generation time counts as latency. The finally keeps that true when the write fails
        // or the client disconnects, and Exchange.recorded makes the second call for an event
        // stream a no-op, so each response is counted exactly once either way.
        if (result instanceof StreamResult s && s.streamBody() instanceof StreamResult.EventsBody) {
            recordAndLog(exchange, result.status());
        }
        try {
            if (req != null && result instanceof StreamResult) {
                // A streaming response outlives handle(): its bytes are still going out when the
                // end-of-request finally runs. Take the upload cleanup with it, or a handler
                // streaming an upload straight back would have the file deleted mid-response.
                writeToWire(result, response, callback, req.takeUploadCleanup());
                return;
            }
            writeToWire(result, response, callback, null);
        } finally {
            recordAndLog(exchange, result.status());
            // After the write, like the stats: analytics adds nothing to the response's latency.
            if (analytics != null && req != null) {
                analytics.observe(req, exchange.match != null ? exchange.match.route() : null, result);
            }
        }
    }

    /**
     * Whether the session cookie for this request should carry {@code Secure} when the app has
     * not set it explicitly (H2). Delegates the policy to {@link SessionOptions#resolveSecure};
     * this method's job is only to extract the two request signals.
     *
     * <p>{@code X-Forwarded-Proto} and {@code X-Forwarded-Host} are honoured only when the
     * immediate peer is a configured trusted proxy — the same trust gate {@link Request#ip()}
     * applies, so a client cannot claim https (or, more to the point, cannot claim anything at all)
     * by sending the header itself.
     *
     * <p>A loopback host is overruled when the browser reports being on an https page of a real
     * host ({@link ProxyHeaders#httpsPageHost}): a TLS-terminating proxy that rewrites {@code Host}
     * — nginx's default — otherwise makes every production request look like local development.
     * That signal can only add {@code Secure}, never remove it, so a forged Origin gains nothing.
     */
    boolean resolveCookieSecure(Map<String, String> headers, String remoteAddr) {
        if (sessionOptions == null) return false; // legacy fallback cookie: unchanged behavior
        boolean forwardedHttps = false;
        if (trustedProxies != null && remoteAddr != null && trustedProxies.isTrusted(remoteAddr)) {
            // L3 review F9: the rightmost entry, from every line. The leftmost was taken before, but
            // behind a proxy that appends (or passes a client's header through) the leftmost entry
            // is the client's own claim. The proxy should set (overwrite) the header.
            String proto = rightmostEntry(headers.get("X-Forwarded-Proto"));
            forwardedHttps = "https".equalsIgnoreCase(proto);
        }
        boolean loopback = isLoopbackHost(ProxyHeaders.effectiveHost(headers::get, remoteAddr, trustedProxies));
        if (loopback) {
            String pageHost = ProxyHeaders.httpsPageHost(headers.get("Origin"), headers.get("Referer"));
            if (pageHost != null) {
                loopback = false;
                ProxyHeaders.warnHostRewrite(pageHost);
            }
        }
        return sessionOptions.resolveSecure(loopback, forwardedHttps);
    }

    /**
     * True when the request's {@code Host} names a loopback address — {@code localhost},
     * {@code 127.0.0.0/8}, or {@code ::1}, with or without a port. A missing or unparseable
     * Host is treated as non-loopback (the safe direction: cookie gets {@code Secure}).
     */
    static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) return false;
        String h = Request.stripPort(host.strip());
        if (h.equalsIgnoreCase("localhost")) return true;
        if (h.equals("::1") || h.equals("0:0:0:0:0:0:0:1")) return true;
        return h.startsWith("127.") && TrustedProxies.isIpLiteral(h);
    }

    /**
     * Serialize a finished {@link Result} onto the Jetty response. No middleware, no cookies.
     *
     * @param onWritten released when the response is done with the request's resources — for a
     *                  streaming response that is when the last byte is on the wire, not when this
     *                  method returns. Null when there is nothing to release.
     */
    private void writeToWire(Result result, Response response, Callback callback,
                             java.io.Closeable onWritten) {
        response.setStatus(result.status());
        response.getHeaders().put("Content-Type", result.contentType());
        for (var entry : result.headers().entrySet()) {
            // Vary is a list, and compression has already put Accept-Encoding on the response by
            // the time we get here. Replacing it with the Result's Vary (HX-Request on every htmx
            // response) would let a shared cache hand gzipped bytes to a client that can't read them.
            if (entry.getKey().equalsIgnoreCase("Vary")) {
                response.getHeaders().put("Vary", mergeVary(response.getHeaders().get("Vary"), entry.getValue()));
                continue;
            }
            response.getHeaders().put(entry.getKey(), entry.getValue());
        }
        // Set-Cookie may repeat — append each value so multiple cookies survive to the wire.
        for (var setCookie : result.setCookies()) {
            response.getHeaders().add("Set-Cookie", setCookie);
        }
        // M7: an after-middleware that sets the app's own CSP (SecurityHeaders) replaced the
        // untrusted response's "sandbox" in the single-value header map. Send sandbox as its own
        // field instead: a browser enforces every CSP header, so the two policies intersect.
        if (result.untrusted
                && !"sandbox".equals(response.getHeaders().get("Content-Security-Policy"))) {
            response.getHeaders().add("Content-Security-Policy", "sandbox");
        }
        if (result.untrusted) {
            // M7: untrusted() set these on the Result, but a header the handler added afterwards
            // or an after-middleware could replace them; enforce them on what actually goes out.
            String type = UntrustedContent.safeType(response.getHeaders().get("Content-Type"));
            response.getHeaders().put("Content-Type", type);
            if (!UntrustedContent.isRasterImage(type)) {
                String disposition = response.getHeaders().get("Content-Disposition");
                if (disposition == null || !disposition.strip().toLowerCase(java.util.Locale.ROOT).startsWith("attachment")) {
                    response.getHeaders().put("Content-Disposition", "attachment");
                }
            }
            response.getHeaders().put("X-Content-Type-Options", "nosniff");
        }
        if (result instanceof StreamResult streamResult) {
            if (HttpMethod.HEAD.is(response.getRequest().getMethod())) {
                // HEAD sends no body, so don't produce one. Jetty would discard the bytes anyway,
                // but an event stream's producer would run until the client left — which a HEAD
                // client has already done — and a file or generator would be read in full for
                // nothing. The headers above already carry Content-Length whenever it is known.
                closeQuietly(onWritten);
                response.write(true, ByteBuffer.allocate(0), callback);
                return;
            }
            writeStream(streamResult, response, callback, onWritten);
            return;
        }
        byte[] bytes;
        if (result.rawBytes() != null) {
            bytes = result.rawBytes();
        } else if (result.body() != null) {
            bytes = result.body().getBytes(StandardCharsets.UTF_8);
        } else {
            bytes = new byte[0];
        }
        closeQuietly(onWritten);
        response.write(true, ByteBuffer.wrap(bytes), callback);
    }

    /**
     * Pumps a {@link StreamResult} to the client with a bounded buffer.
     *
     * <p>File and stream bodies go through {@code Content.copy}, which is asynchronous and applies
     * backpressure — it reads the next chunk only once the previous one has been flushed, so a slow
     * client throttles the read instead of filling memory. A writer body is generated inline on the
     * request thread (a virtual thread, where blocking on the socket is the right thing to do).
     *
     * <p>Whatever the shape, once the first chunk is written the status line is gone: a failure
     * after that point can only be signalled by failing the callback, which aborts the connection.
     * A truncated transfer is a visible error to the client; a short 200 would not be.
     */
    private void writeStream(StreamResult result, Response response, Callback callback,
                             java.io.Closeable onWritten) {
        Callback wrapped = Callback.from(
            () -> closeQuietly(onWritten),
            t -> {
                closeQuietly(onWritten);
                Log.event("response.stream.failed", Map.of(
                    "status", result.status(),
                    "error", Redactor.redactMessage(String.valueOf(t))));
            });
        // Callback.from(Runnable, Consumer) builds a callback whose completion does NOT propagate,
        // so chain the real one explicitly: release our resources first, then complete the request.
        Callback completing = new Callback() {
            @Override
            public void succeeded() {
                wrapped.succeeded();
                callback.succeeded();
            }

            @Override
            public void failed(Throwable t) {
                wrapped.failed(t);
                callback.failed(t);
            }
        };

        switch (result.streamBody()) {
            case StreamResult.FileBody file -> {
                Content.Source source;
                try {
                    source = Content.Source.from(file.path(), file.offset(), file.length());
                } catch (Throwable t) {
                    completing.failed(t);
                    return;
                }
                Content.copy(source, response, completing);
            }
            case StreamResult.StreamBody stream ->
                Content.copy(Content.Source.from(stream.stream()), response, completing);
            case StreamResult.WriterBody writer -> {
                // Deliberately NOT try-with-resources. Closing this stream writes the terminal
                // chunk, which completes the response *successfully* — so an automatic close on
                // the exception path would turn a generator that died halfway into a clean 200
                // carrying a silently truncated body. The close happens only when the writer
                // returned normally; a failure aborts instead.
                var out = Content.Sink.asOutputStream(response);
                try {
                    writer.writer().accept(out);
                    out.close();
                } catch (Throwable t) {
                    completing.failed(t);
                    return;
                }
                completing.succeeded();
            }
            case StreamResult.EventsBody events -> {
                var stream = new EventStream(Content.Sink.asOutputStream(response));
                // Server stop or idle timeout: Jetty fails the request without a write of ours
                // failing, so wake the producer from here rather than at its next send.
                response.getRequest().addFailureListener(stream::disconnect);
                Throwable failure = stream.run(events.producer());
                if (failure == null) {
                    completing.succeeded();
                } else if (stream.disconnected()) {
                    // The client leaving is how an event stream normally ends, not a failed
                    // response, so skip the response.stream.failed event.
                    closeQuietly(onWritten);
                    callback.failed(failure);
                } else {
                    completing.failed(failure);
                }
            }
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (Throwable t) {
            Log.warn("failed to release request resources after response: " + Redactor.redactMessage(t.toString()));
        }
    }

    /**
     * 404 for the no-route-matched path. In dev mode the body lists up to 5 same-method
     * registered route patterns to catch fat-fingered paths —
     * {@code Not Found: GET /user/42 — registered: GET /users/{id}, GET /users} —
     * preferring patterns that share a path prefix with the request (longest shared
     * character prefix first, registration order on ties), falling back to any
     * same-method patterns when none share more than the leading "/". Production
     * behavior is unchanged (plain "Not Found"; registered routes are not disclosed).
     * Deliberately NOT applied to the {@link NotFoundException} catch path: there a
     * handler on an existing route chose to 404, so route suggestions are noise.
     */
    private Result noRouteFound(String method, String path) {
        if (!devMode) return Result.notFound();
        List<String> sameMethod = new ArrayList<>();
        for (var route : router.routes()) {
            if (route.method().equals(method) && !sameMethod.contains(route.pattern())) {
                sameMethod.add(route.pattern());
            }
        }
        if (sameMethod.isEmpty()) return Result.notFound();
        var candidates = new ArrayList<>(sameMethod);
        candidates.sort(java.util.Comparator.comparingInt(p -> -commonPrefixLength(path, p)));
        List<String> picks = new ArrayList<>();
        for (var pattern : candidates) {
            if (commonPrefixLength(path, pattern) <= 1) break; // sorted: rest share at most "/"
            picks.add(pattern);
            if (picks.size() == 5) break;
        }
        if (picks.isEmpty()) {
            picks = sameMethod.subList(0, Math.min(5, sameMethod.size()));
        }
        var body = new StringBuilder("Not Found: ").append(method).append(' ').append(path)
            .append(" — registered: ");
        for (int i = 0; i < picks.size(); i++) {
            if (i > 0) body.append(", ");
            body.append(method).append(' ').append(picks.get(i));
        }
        return Result.error(404, body.toString());
    }

    /**
     * Union of two {@code Vary} values, keeping {@code existing}'s tokens first and skipping
     * duplicates case-insensitively. {@code *} on either side wins outright.
     */
    static String mergeVary(String existing, String added) {
        if (existing == null || existing.isBlank()) return added;
        if (added == null || added.isBlank()) return existing;
        var tokens = new java.util.LinkedHashMap<String, String>();
        for (String value : new String[]{existing, added}) {
            for (String token : value.split(",")) {
                String t = token.trim();
                if (t.equals("*")) return "*";
                if (!t.isEmpty()) tokens.putIfAbsent(t.toLowerCase(java.util.Locale.ROOT), t);
            }
        }
        return String.join(", ", tokens.values());
    }

    /**
     * Add {@code HX-Request} to an existing {@code Vary} value (M3), or return it alone when there
     * is none. Idempotent: a handler that already declared {@code HX-Request} isn't given a
     * duplicate. Matching is case-insensitive on the token, since field names in a {@code Vary}
     * list are case-insensitive.
     */
    private static String appendVary(String existing) {
        if (existing == null || existing.isBlank()) {
            return "HX-Request";
        }
        for (String token : existing.split(",")) {
            if (token.trim().equalsIgnoreCase("HX-Request") || token.trim().equals("*")) {
                return existing;
            }
        }
        return existing + ", HX-Request";
    }

    /** Length of the common leading character prefix of {@code a} and {@code b}. */
    private static int commonPrefixLength(String a, String b) {
        int max = Math.min(a.length(), b.length());
        int i = 0;
        while (i < max && a.charAt(i) == b.charAt(i)) i++;
        return i;
    }

    /** True if any segment starts with {@code .}, except a first segment of exactly {@code .well-known}. */
    private static boolean hasHiddenSegment(String relativePath) {
        String[] segments = relativePath.split("/");
        for (int i = 0; i < segments.length; i++) {
            if (segments[i].startsWith(".") && !(i == 0 && segments[i].equals(".well-known"))) return true;
        }
        return false;
    }

    /**
     * M2: true if a raw (still encoded) static path spells something non-canonically: a
     * percent-escape of an RFC 3986 unreserved character ({@code ALPHA DIGIT - . _ ~}, either hex
     * case), an escape written with non-ASCII "hex digits" (which {@link Route#decodeSegment}
     * would otherwise decode), or a separator smuggled in as {@code %2F}, {@code %5C} or a bare
     * {@code \}. Escapes of everything else ({@code %20}, UTF-8 bytes, reserved characters such as
     * {@code %26} or {@code %40}) stay legitimate.
     *
     * <p>Jetty's default URI compliance already answers the separator forms, {@code //} and
     * encoded dot segments with a 400, but the static lookup does not rely on that: an encoded
     * separator or dot ({@code %2F}, {@code %5C}, {@code %2E}) is refused here, a raw {@code .}
     * or {@code ..} segment is refused for every request ({@link Router#hasDotSegment}), and an
     * empty segment or a trailing slash fails the exact-spelling comparison in
     * {@code serveStaticFile}. This method covers only what it lists; path parameters
     * ({@code ;x=1}) are not interpreted and are looked up as part of the literal name.
     */
    static boolean hasNonCanonicalEscape(String rawPath) {
        for (int i = 0; i < rawPath.length(); i++) {
            char c = rawPath.charAt(i);
            if (c == '\\') return true;
            if (c != '%' || i + 2 >= rawPath.length()) continue;
            char h = rawPath.charAt(i + 1), l = rawPath.charAt(i + 2);
            int hi = Character.digit(h, 16), lo = Character.digit(l, 16);
            if (hi < 0 || lo < 0) continue; // malformed: decodeSegment leaves the segment literal
            if (h > 0x7F || l > 0x7F) return true;
            char decoded = (char) ((hi << 4) | lo);
            if ((decoded >= 'a' && decoded <= 'z') || (decoded >= 'A' && decoded <= 'Z')
                    || (decoded >= '0' && decoded <= '9') || "-._~/\\".indexOf(decoded) >= 0) {
                return true;
            }
            i += 2;
        }
        return false;
    }

    /**
     * M2: true if every name in {@code requested} (relative to the served directory) is the name
     * stored on disk, byte for byte. A case-insensitive volume opens {@code PRIVATE/x} as
     * {@code private/x}, and a normalization-insensitive one opens an NFD name as its NFC twin;
     * both are spellings a raw-path guard never saw. {@code toRealPath} reports stored names.
     *
     * <p>The common case costs a string compare: no link inside the tree, so the real path's tail
     * is the request itself. Otherwise (a link, or a folded spelling) walk the names: each must be
     * the stored name of its own entry ({@code NOFOLLOW_LINKS}, so a link is judged by its own
     * name, not its target's), and the walk continues from the link-resolved directory. Links
     * that stay inside the tree keep working; the caller has already checked containment.
     */
    private static boolean requestedNamesAreStored(Path baseReal, Path requested, Path realFile)
            throws java.io.IOException {
        if (baseReal.relativize(realFile).toString().equals(requested.toString())) return true;
        Path dir = baseReal;
        for (Path name : requested) {
            Path entry = dir.resolve(name.toString());
            Path stored = entry.toRealPath(java.nio.file.LinkOption.NOFOLLOW_LINKS).getFileName();
            if (stored == null || !stored.toString().equals(name.toString())) return false;
            dir = entry.toRealPath();
        }
        return true;
    }

    /** Set once {@link #warnIfProxyNotTrusted} has warned; it warns once per process. */
    private final java.util.concurrent.atomic.AtomicBoolean warnedProxyNotTrusted =
        new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * L5: a private-network peer sending forwarding headers is almost always the app's own reverse
     * proxy. If it isn't trusted, {@code req.ip()} is the proxy's address for every client: a
     * per-IP rate limit becomes one bucket that any one client can exhaust for everyone, and
     * analytics sees one visitor. Warns once. A public peer sending them is just a client, whose
     * headers are rightly ignored.
     */
    private void warnIfProxyNotTrusted(Map<String, String> headers, String remoteAddr) {
        if (warnedProxyNotTrusted.get() || remoteAddr == null) return;
        if (headers.get("X-Forwarded-For") == null && headers.get("Forwarded") == null) return;
        if (trustedProxies != null && trustedProxies.isTrusted(remoteAddr)) return;
        if (!TrustedProxies.isIpLiteral(remoteAddr)) return;
        try {
            if (Http.isPublicAddress(java.net.InetAddress.getByName(remoteAddr))) return;
        } catch (java.net.UnknownHostException e) {
            return;
        }
        if (!warnedProxyNotTrusted.compareAndSet(false, true)) return;
        Log.warn("Requests from " + remoteAddr + " carry X-Forwarded-For/Forwarded, but "
            + (trustedProxies == null ? "no trusted proxies are configured"
                                      : "that address isn't in trustedProxies")
            + ", so the headers are ignored and req.ip() is " + remoteAddr + " for every client "
            + "behind it: per-IP rate limits share one bucket and analytics sees one visitor. If it "
            + "is your reverse proxy, add its address or its network's CIDR with "
            + "app.trustedProxies(...) (the scaffold reads TRUSTED_PROXIES). Logged once.");
    }

    /** Route patterns already warned about by {@link #warnIfReadMethodWrote}. */
    private final Set<String> warnedReadWrites = ConcurrentHashMap.newKeySet();

    /**
     * Dev-mode nudge: a GET (or HEAD, which falls back to the GET route) whose transaction wrote.
     * With SameSite=Lax cookies a top-level cross-site GET carries the session, so a state-changing
     * GET is CSRF-able, and CSRF protection only covers POST/PUT/DELETE/PATCH. Warns once per route
     * pattern. Counts {@code Database} insert/update/delete/deleteBy/sql; raw {@code jdbc(...)}
     * can't be classified and isn't counted.
     */
    private void warnIfReadMethodWrote(Exchange exchange, Database db) {
        if (!devMode || db.writeCount() == 0) return;
        String method = exchange.method;
        if (!"GET".equals(method) && !"HEAD".equals(method)) return;
        String pattern = routeKey(exchange.match);
        if (!warnedReadWrites.add(pattern)) return;
        Log.warn(method + " " + pattern + " wrote to the database. GET requests should be safe: "
            + "cookies are sent on cross-site top-level GETs (SameSite=Lax) and CSRF protection only "
            + "covers POST/PUT/PATCH/DELETE, so a state-changing GET can be triggered from another site. "
            + "Make this a POST (or PUT/DELETE) route.");
    }

    /** True for the assets bundled in the jar and served at fixed {@code /__brace/} paths. */
    private boolean isBundledAsset(String requestPath) {
        return ("/__brace/csrf-htmx.js".equals(requestPath) && csrfHtmxJs != null)
            || ("/__brace/htmx.min.js".equals(requestPath) && htmxJs != null)
            || OPS_ASSETS.containsKey(requestPath);
    }

    /**
     * The static mapping that serves {@code requestPath}, or null: the first (longest-prefix)
     * mapping covering it. Null for a bundled asset, which is served ahead of any mapping and
     * is always public. Chosen once per request, so the mapping whose access requirements ran
     * is the mapping that serves (M3).
     */
    private StaticFileMapping staticMappingFor(String requestPath) {
        if (staticFileMappings.isEmpty() || isBundledAsset(requestPath)) return null;
        for (var mapping : staticFileMappings) {
            if (mapping.covers(requestPath)) return mapping;
        }
        return null;
    }

    /**
     * Serves a bundled asset, or a file from {@code mapping} (the result of
     * {@link #staticMappingFor}, whose access requirements the caller has already run). Null
     * when the path is neither.
     */
    private Result serveStaticFile(Request request, StaticFileMapping mapping) {
        String requestPath = request.path();
        if ("/__brace/csrf-htmx.js".equals(requestPath) && csrfHtmxJs != null) {
            String cacheControl = "public, max-age=0, must-revalidate";
            if (isNotModified(request, csrfHtmxEtag, 0)) {
                return Result.notModified().header("ETag", csrfHtmxEtag).header("Cache-Control", cacheControl);
            }
            return Result.bytes(csrfHtmxJs, "text/javascript; charset=utf-8")
                .header("X-Content-Type-Options", "nosniff")
                .header("ETag", csrfHtmxEtag)
                .header("Cache-Control", cacheControl);
        }
        if ("/__brace/htmx.min.js".equals(requestPath) && htmxJs != null) {
            // Bundled, version-pinned asset served from memory. NOT immutable — a brace upgrade can
            // change the bytes at this fixed URL — so use an ETag + revalidate-always, letting
            // browsers skip the ~50KB re-download on each page via a conditional GET (L21).
            String cacheControl = "public, max-age=0, must-revalidate";
            if (isNotModified(request, htmxEtag, 0)) {
                return Result.notModified()
                    .header("ETag", htmxEtag)
                    .header("Cache-Control", cacheControl);
            }
            return Result.bytes(htmxJs, "text/javascript; charset=utf-8")
                .header("X-Content-Type-Options", "nosniff")
                .header("ETag", htmxEtag)
                .header("Cache-Control", cacheControl);
        }
        BundledAsset opsAsset = OPS_ASSETS.get(requestPath);
        if (opsAsset != null) {
            // Like htmx: a fixed URL whose bytes change with a brace upgrade, so revalidate always.
            String cacheControl = "public, max-age=0, must-revalidate";
            if (isNotModified(request, opsAsset.etag(), 0)) {
                return Result.notModified().header("ETag", opsAsset.etag()).header("Cache-Control", cacheControl);
            }
            return Result.bytes(opsAsset.bytes(), opsAsset.contentType())
                .header("X-Content-Type-Options", "nosniff")
                .header("ETag", opsAsset.etag())
                .header("Cache-Control", cacheControl);
        }
        if (mapping != null) {
            String prefix = mapping.urlPrefix();

            String relativePath = requestPath.substring(prefix.length());
            if (relativePath.startsWith("/")) {
                relativePath = relativePath.substring(1);
            }

            // M2: path guards (before/after middleware, a reverse proxy's location block) match
            // the RAW path, and the lookup below decodes it. So the file must be reachable only
            // at its canonical spelling, or "/files/%70rivate/x" reaches what a guard on
            // "/files/private/*" protects. A canonical URL never percent-encodes an unreserved
            // character; anything that does is another spelling of a plainer path, so it's a 404.
            if (hasNonCanonicalEscape(relativePath)) {
                return Result.notFound();
            }

            // Decode BEFORE the traversal checks (H3). Serving from the raw path meant
            // /assets/my%20file.css looked for a literal "my%20file.css" and 404'd; decoding
            // after the ".." check would have been worse, letting %2e%2e slip past it.
            // A %2F or %5C would decode to a separator the guards never saw; Jetty 400s those and
            // hasNonCanonicalEscape refused them above. The checks below run on what reaches disk.
            relativePath = Route.decodePath(relativePath);

            if (relativePath.isEmpty() || relativePath.contains("..")) {
                return Result.notFound();
            }

            // Dotfiles (.env, .git/config, .htaccess…) under a mapped directory are never served.
            // Only a leading .well-known segment is let through (ACME, security.txt, app-site
            // association). Runs on the decoded path, so %2e-encoded names can't slip past.
            if (hasHiddenSegment(relativePath)) {
                return Result.notFound();
            }

            Path baseDir = Path.of(mapping.directory()).toAbsolutePath().normalize();
            Path filePath = baseDir.resolve(relativePath).normalize();

            if (!filePath.startsWith(baseDir)) {
                return Result.notFound();
            }

            // M2 review: resolve() and normalize() are forgiving. They drop a trailing
            // separator and collapse an empty or "." segment, so "exact.txt/" and "v2//app.js"
            // open the same file as the plain spelling while skipping a guard written for it.
            // The path that will be opened, written back out, must be the requested path
            // character for character. (Jetty's default URI compliance already answers "//"
            // with a 400; this does not depend on it.)
            String opened = baseDir.relativize(filePath).toString().replace(java.io.File.separatorChar, '/');
            if (relativePath.endsWith("/") || relativePath.contains("//") || !opened.equals(relativePath)) {
                return Result.notFound();
            }

            // H1: the check above is lexical — Path.normalize() collapses ".." in the *string*
            // and does not resolve symlinks, while the reads below follow them. A symlink under
            // the served directory pointing outside it therefore passed containment and served
            // the target's bytes. Re-check against the real (link-resolved) paths so containment
            // holds in the filesystem, not just in the path text. Links that stay inside the
            // served tree keep working. IOException here means missing/broken/unreadable → 404.
            Path realFile;
            try {
                realFile = filePath.toRealPath();
                Path baseReal = baseDir.toRealPath();
                if (!realFile.startsWith(baseReal)) {
                    return Result.notFound();
                }
                // M3 review: start() refuses mappings with different access on overlapping
                // directories, but it sees the filesystem as it was then. If this mapping's
                // directory has since become a link into another mapping's tree (or the reverse),
                // the file is that mapping's to guard, so it isn't served from here.
                if (insideMappingWithOtherAccess(mapping, realFile)) {
                    return Result.notFound();
                }
                // M2: the second spelling a case-insensitive volume (macOS, Windows) accepts.
                // "/files/PRIVATE/x" opens private/x there while skipping a guard on
                // "/files/private/*", so every requested name must be the name stored on disk.
                if (!requestedNamesAreStored(baseReal, baseDir.relativize(filePath), realFile)) {
                    return Result.notFound();
                }
            } catch (java.io.IOException e) {
                return Result.notFound();
            }

            BasicFileAttributes attrs;
            try {
                // One stat for existence + regular-file + size + mtime, vs four separate File
                // syscalls (exists/isFile/length/lastModified) on this hot path.
                attrs = Files.readAttributes(realFile, BasicFileAttributes.class);
            } catch (java.io.IOException e) {
                return Result.notFound(); // missing file (NoSuchFileException) or unreadable
            }
            if (!attrs.isRegularFile()) {
                return Result.notFound();
            }

            // L21: emit validators + Cache-Control so browsers/CDNs can cache and revalidate.
            // Only a "?v=" whose value matches the file's CURRENT content fingerprint (the one
            // Assets.url would mint) earns the immutable year — a stale or hand-rolled "?v=" falls
            // back to revalidate-always, so wrong/old bytes are never pinned content-addressed.
            // Otherwise the client holding a current copy revalidates via a cheap conditional GET.
            long mtime = attrs.lastModifiedTime().toMillis();
            long length = attrs.size();
            String etag = "\"" + Long.toHexString(length) + "-" + Long.toHexString(mtime) + "\"";
            String version = request.queryParam("v");
            // Decoded URL path: Assets resolves it back to a file, so it has to see the same
            // name the lookup above did, or an encoded filename never matches its fingerprint.
            String decodedUrlPath = prefix + (prefix.endsWith("/") ? "" : "/") + relativePath;
            boolean immutable = !mapping.guarded() && version != null
                && version.equals(Assets.currentVersion(decodedUrlPath));
            // M3: a file behind access requirements is per-user. "private" keeps it out of shared
            // caches; "no-cache" makes the browser revalidate each use, and the revalidation runs
            // the guard again, so a copy isn't shown from cache after logout. That also rules out
            // the immutable year, fingerprint or not.
            String cacheControl = mapping.guarded() ? "private, no-cache"
                : immutable ? "public, max-age=31536000, immutable"
                : "public, max-age=0, must-revalidate";

            if (isNotModified(request, etag, mtime)) {
                return Result.notModified()
                    .header("ETag", etag)
                    .header("Cache-Control", cacheControl);
            }

            try {
                // M7: an untrusted directory takes its types from the upload allowlist, not the
                // asset table, so an uploaded .html/.svg/.js is octet-stream, never text/html. A
                // file that resolves into an untrusted directory is untrusted whichever mapping
                // reached it: registration refuses nested directories, but a symlink made later
                // could still put one under the other.
                boolean untrusted = mapping.mode() == StaticFiles.UNTRUSTED || insideUntrustedDirectory(realFile);
                String contentType = untrusted
                    ? UntrustedContent.typeForName(filePath.toString())
                    : contentTypeForPath(filePath.toString());
                // Streamed, not read whole: this used to be Files.readAllBytes, so serving a large
                // asset cost its full size in heap for every concurrent request. Range support
                // rides along with the streaming result, which is what makes seeking in a served
                // video work rather than re-fetching from byte zero.
                Result result = Result.file(realFile, contentType)
                    .header("X-Content-Type-Options", "nosniff")
                    .header("ETag", etag)
                    .header("Cache-Control", cacheControl);
                if (mtime > 0) {
                    result.header("Last-Modified", DateGenerator.formatDate(mtime));
                }
                return untrusted ? result.untrusted() : result;
            } catch (Exception e) {
                return Result.error(500, "Internal Server Error");
            }
        }
        return null;
    }

    /** True if {@code realFile} is inside the (link-resolved) directory of a mapping whose access differs. */
    private boolean insideMappingWithOtherAccess(StaticFileMapping serving, Path realFile) {
        for (var other : staticFileMappings) {
            if (other == serving || serving.sameAccessAs(other)) continue;
            Path dir = realPathOrNearest(Path.of(other.directory()).toAbsolutePath().normalize());
            if (realFile.startsWith(dir)) return true;
        }
        return false;
    }

    private boolean insideUntrustedDirectory(Path realFile) {
        for (var mapping : staticFileMappings) {
            if (mapping.mode() != StaticFiles.UNTRUSTED) continue;
            Path dir = realPathOrNearest(Path.of(mapping.directory()).toAbsolutePath().normalize());
            if (realFile.startsWith(dir)) return true;
        }
        return false;
    }

    /**
     * {@code path} with symlinks resolved; for a path that doesn't exist yet, its nearest existing
     * ancestor resolved, plus the rest as written.
     */
    static Path realPathOrNearest(Path path) {
        Path existing = path;
        while (existing != null && !Files.exists(existing)) existing = existing.getParent();
        if (existing == null) return path;
        try {
            return existing.toRealPath().resolve(existing.relativize(path));
        } catch (java.io.IOException e) {
            return path;
        }
    }

    /** True when the client's conditional-GET headers show it already holds the current resource. */
    private static boolean isNotModified(Request request, String etag, long mtime) {
        String ifNoneMatch = request.header("If-None-Match");
        if (ifNoneMatch != null) {
            // ETag wins over If-Modified-Since per RFC 9110 when both are present.
            if (ifNoneMatch.trim().equals("*")) return true;
            String want = stripWeakPrefix(etag);
            for (String candidate : ifNoneMatch.split(",")) {
                if (stripWeakPrefix(candidate.trim()).equals(want)) return true;
            }
            return false;
        }
        String ifModifiedSince = request.header("If-Modified-Since");
        if (ifModifiedSince != null && mtime > 0) {
            long since = DateParser.parseDate(ifModifiedSince);
            // HTTP dates carry second resolution — compare truncated to seconds.
            return since >= 0 && mtime / 1000 <= since / 1000;
        }
        return false;
    }

    private static String stripWeakPrefix(String etag) {
        return etag.startsWith("W/") ? etag.substring(2) : etag;
    }

    private String contentTypeForPath(String path) {
        int dot = path.lastIndexOf('.');
        if (dot < 0) return "application/octet-stream";
        String ext = path.substring(dot + 1).toLowerCase();
        return switch (ext) {
            case "html", "htm" -> "text/html; charset=utf-8";
            case "css"         -> "text/css; charset=utf-8";
            case "js"          -> "text/javascript; charset=utf-8";
            case "json"        -> "application/json";
            case "png"         -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif"         -> "image/gif";
            case "svg"         -> "image/svg+xml";
            case "ico"         -> "image/x-icon";
            case "woff"        -> "font/woff";
            case "woff2"       -> "font/woff2";
            case "ttf"         -> "font/ttf";
            case "pdf"         -> "application/pdf";
            default            -> "application/octet-stream";
        };
    }

    /**
     * Expiry horizon (seconds) stamped into the encrypted session payload (_exp), derived from
     * the app's SessionOptions.maxAge when positive; otherwise 0, which tells Session to use its
     * 14-day default. This is the server-enforced session lifetime (M2), independent of the
     * client-side Max-Age cookie hint. Expiry is fixed from last write — there is no sliding
     * refresh, so a session re-mints (and its window extends) only when a handler modifies it.
     */
    private long sessionMaxAgeSeconds() {
        if (sessionOptions != null && sessionOptions.maxAge() != null
                && sessionOptions.maxAge().getSeconds() > 0) {
            return sessionOptions.maxAge().getSeconds();
        }
        return 0;
    }

    /**
     * The socket peer's address as every part of Brace sees it (L6 review): Jetty reports an IPv6
     * peer in brackets ({@code [0:0:0:0:0:0:0:1]}), which is stripped here, once, where the
     * address enters the framework, so trust checks, {@code perIp} buckets, {@code req.ip()},
     * logs, analytics and the ops audit all see the same unbracketed literal. A zone id is kept.
     */
    static String peerAddress(org.eclipse.jetty.server.Request request) {
        String raw = TrustedProxies.unbracket(org.eclipse.jetty.server.Request.getRemoteAddr(request));
        // L3 final review: and in the canonical form req.ip() returns (::1, not 0:0:0:0:0:0:0:1).
        String canonical = TrustedProxies.canonical(raw);
        return canonical != null ? canonical : raw;
    }

    /**
     * The request's headers as the single-value, case-insensitive map {@link Request} reads, built
     * the same way for HTTP requests and WebSocket upgrades (L3 review). A header sent on several
     * lines keeps its last line, except those whose lines the framework reads as one list, which
     * are joined in wire order: {@code Cookie} with {@code "; "} (RFC 9113 8.2.3), so both paths
     * see every cookie and a repeated name resolves to its first occurrence, and the forwarding
     * headers ({@code X-Forwarded-For}, {@code Forwarded}, {@code X-Forwarded-Proto},
     * {@code X-Forwarded-Host}) with {@code ","} (RFC 9110 5.3), so the rightmost entry is the
     * last proxy's however a client split its own lines.
     */
    static Map<String, String> headerMap(org.eclipse.jetty.http.HttpFields fields) {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (var field : fields) {
            String name = field.getName();
            String value = field.getValue() == null ? "" : field.getValue();
            String separator = listSeparator(name);
            if (separator == null) {
                headers.put(name, value);
            } else {
                headers.merge(name, value, (earlier, later) -> earlier + separator + later);
            }
        }
        return headers;
    }

    private static String listSeparator(String name) {
        if (name.equalsIgnoreCase("Cookie")) return "; ";
        if (name.equalsIgnoreCase("X-Forwarded-For") || name.equalsIgnoreCase("Forwarded")
                || name.equalsIgnoreCase("X-Forwarded-Proto") || name.equalsIgnoreCase("X-Forwarded-Host")) {
            return ",";
        }
        return null;
    }

    /**
     * The rightmost entry of a comma-separated forwarding header value (L3 review F9), stripped;
     * null if there is none. A proxy that appends puts its own entry last, so this is the value the
     * nearest trusted proxy vouched for; anything to its left came from further away, ultimately
     * the client.
     */
    static String rightmostEntry(String list) {
        if (list == null) return null;
        String[] entries = list.split(",");
        for (int i = entries.length - 1; i >= 0; i--) {
            String entry = entries[i].strip();
            if (!entry.isEmpty()) return entry;
        }
        return null;
    }

    /**
     * Every instance of header {@code name}, in wire order, joined with {@code ","} (a list
     * header's lines are one comma-separated list, RFC 9110 5.3), or null if there is none (L3).
     * Used for the forwarding header, where the single-value request header map would keep only
     * the last line.
     */
    static String joinedFieldValues(org.eclipse.jetty.http.HttpFields fields, String name) {
        StringBuilder joined = null;
        for (var field : fields) {
            if (field.is(name)) {
                if (joined == null) {
                    joined = new StringBuilder(field.getValue() == null ? "" : field.getValue());
                } else {
                    joined.append(',').append(field.getValue() == null ? "" : field.getValue());
                }
            }
        }
        return joined == null ? null : joined.toString();
    }

    /**
     * Build the request's Session from the cookie (or a fresh one when sessions are off).
     * Deliberately does NOT consume flash: a session built for a before-middleware guard
     * may belong to a request whose handler can never render flash (a plain-Handler JSON
     * or polling route) or to a short-circuiting redirect — consuming here would destroy
     * a pending flash message before the page that should show it ever renders. Flash is
     * consumed lazily at View render time (or by an explicit {@code session.flash(key)} read).
     */
    private Session buildSession(Map<String, String> headers, String cookieName) {
        if (sessionSecret != null) {
            sessionDecrypts.increment();
            String cookieHeader = headers.get("Cookie");
            return decodeSession(parseCookieValue(cookieHeader, cookieName));
        }
        return new Session();
    }

    /**
     * The session cookie's attributes for one request: its {@code Secure} resolution (H2) and its
     * name (M10). Threaded through the response choke point so the cookie a request reads and the
     * one it writes always agree.
     */
    record CookieSpec(boolean secure, String name) {
        static final CookieSpec DEFAULT = new CookieSpec(true, SessionOptions.COOKIE_NAME);
    }

    /**
     * Resolves {@link CookieSpec} for a request. {@code Secure} may be inferred from the browser's
     * https {@code Origin}/{@code Referer} when a proxy rewrites {@code Host} to loopback, and those
     * headers come and go between requests (a typed URL carries neither). The name must not move
     * with them, or a request without them reads a different cookie than the one before it, so the
     * {@code __Host-} decision uses only the stable signals: {@code Secure} and a non-loopback host
     * (plus {@code Path=/} and no {@code Domain}). Behind a Host-rewriting proxy the name is
     * therefore always {@code brace_session} — the warned-about setup keeps working, without the
     * prefix's protection until the proxy passes the real host.
     */
    CookieSpec cookieSpec(Map<String, String> headers, String remoteAddr) {
        boolean secure = resolveCookieSecure(headers, remoteAddr);
        boolean loopback = isLoopbackHost(ProxyHeaders.effectiveHost(headers::get, remoteAddr, trustedProxies));
        String name = sessionOptions != null ? sessionOptions.cookieName(secure && !loopback) : SessionOptions.COOKIE_NAME;
        return new CookieSpec(secure, name);
    }

    /** Server-side session check (M10), or null. Set by {@link Brace} before start. */
    private SessionValidator sessionValidator;

    // H3: whether request data found in a query string throws (dev mode, Brace.test()) or logs.
    private volatile boolean strictQueryChecks;

    void setStrictQueryChecks(boolean strict) {
        this.strictQueryChecks = strict;
    }

    void setSessionValidator(SessionValidator validator) {
        this.sessionValidator = validator;
    }

    /**
     * Opens a session cookie value — current secret first, then any previous ones (M10) — and runs
     * the app's {@link SessionValidator} on a non-empty result; a rejected session comes back
     * empty and marked to clear the client's cookie. Shared with the WebSocket upgrade, so a
     * socket can't carry a session a request couldn't.
     */
    Session decodeSession(String cookieValue) {
        // M7: the previous secrets always travel with their lifetime bound.
        Session session = sessionOptions != null
            ? Session.fromCookie(cookieValue, sessionSecret,
                sessionOptions.previousSecrets(), sessionOptions.maxPreviousAbsoluteSeconds())
            : Session.fromCookie(cookieValue, sessionSecret);
        if (sessionValidator != null && !session.isEmpty() && !sessionValidator.isValid(session)) {
            return Session.invalidated();
        }
        return session;
    }

    /** POST, PUT, DELETE and PATCH: the methods CSRF protection covers. */
    static boolean isMutating(String method) {
        return method.equals("POST") || method.equals("PUT")
            || method.equals("DELETE") || method.equals("PATCH");
    }

    /**
     * M2: whether a mutating request came from another site, by the browser's own account of it.
     * {@code Sec-Fetch-Site} when present (every current browser sends it): only
     * {@code cross-site} is refused; {@code same-site} (a sibling subdomain) and {@code none}
     * (typed or bookmarked) pass. Otherwise the {@code Origin} host must be the host the client
     * addressed; an unparseable or {@code null} Origin is refused. No header at all (curl, a
     * server-to-server client) passes: such a client carries no ambient cookie to abuse.
     */
    boolean isCrossSite(Map<String, String> headers, String remoteAddr) {
        String site = headers.get("Sec-Fetch-Site");
        if (site != null) return site.strip().equalsIgnoreCase("cross-site");
        String origin = headers.get("Origin");
        if (origin == null || origin.isBlank()) return false;
        String host = ProxyHeaders.effectiveHost(headers::get, remoteAddr, trustedProxies);
        if (Brace.originAllowed(origin, host, List.of())) return false;
        // A proxy rewriting Host to loopback makes a same-site Origin look foreign; say so once.
        // (Browsers that send Sec-Fetch-Site never reach this.)
        if (host != null && isLoopbackHost(host)) {
            String pageHost = ProxyHeaders.httpsPageHost(origin, null);
            if (pageHost != null) ProxyHeaders.warnHostRewrite(pageHost);
        }
        return true;
    }

    /**
     * One directive of a {@code Cache-Control} value: its name in lower case, whether it has an
     * argument ({@code max-age=60}, {@code private="set-cookie"}), and its text as written.
     */
    record CacheDirective(String name, boolean hasArgument, String text) {}

    /**
     * The directives of a {@code Cache-Control} value (RFC 9111 5.2), split on commas that are not
     * inside a quoted-string (a backslash escapes the next character in one). This is the one
     * reader of {@code Cache-Control} in the framework (M3 final review): word-matching the
     * header's text took {@code x="no-store"} for {@code no-store} and {@code no-cache="private"}
     * for {@code private}, so such a response went out with a session cookie and nothing keeping
     * it from a shared cache. An unterminated quoted-string runs to the end of the value: nothing
     * inside it is a directive. Empty list elements are skipped.
     */
    static List<CacheDirective> cacheDirectives(String cacheControl) {
        var directives = new ArrayList<CacheDirective>();
        if (cacheControl == null) return directives;
        int start = 0;
        boolean quoted = false;
        for (int i = 0; i <= cacheControl.length(); i++) {
            char c = i < cacheControl.length() ? cacheControl.charAt(i) : ',';
            if (i < cacheControl.length()) {
                if (quoted && c == '\\') {
                    i++;
                    continue;
                }
                if (c == '"') {
                    quoted = !quoted;
                    continue;
                }
                if (c != ',' || quoted) continue;
            }
            String text = cacheControl.substring(start, Math.min(i, cacheControl.length())).strip();
            start = i + 1;
            if (text.isEmpty()) continue;
            int eq = text.indexOf('=');
            int quote = text.indexOf('"');
            boolean hasArgument = eq >= 0 && (quote < 0 || eq < quote);
            String name = (hasArgument ? text.substring(0, eq) : text).strip().toLowerCase(java.util.Locale.ROOT);
            directives.add(new CacheDirective(name, hasArgument, text));
        }
        return directives;
    }

    /** The directive names of a {@code Cache-Control} value, lower-cased, in order. */
    static List<String> cacheDirectiveNames(String cacheControl) {
        return cacheDirectives(cacheControl).stream().map(CacheDirective::name).toList();
    }

    /** True if {@code directives} has the bare directive {@code name} (no argument). */
    private static boolean hasBareDirective(List<CacheDirective> directives, String name) {
        for (var d : directives) {
            if (!d.hasArgument() && d.name().equals(name)) return true;
        }
        return false;
    }

    /**
     * {@code cacheControl} made safe for a response that carries a session cookie: {@code public}
     * is dropped, and {@code private} is put first unless the value already has a bare
     * {@code private} or {@code no-store}. Every other directive is kept as written.
     * {@code private="field"} does not count: it withholds only the named field from a shared
     * cache, and not every cache honors it.
     */
    static String privateCacheControl(String cacheControl) {
        var directives = cacheDirectives(cacheControl);
        boolean hadPublic = directives.removeIf(d -> !d.hasArgument() && d.name().equals("public"));
        boolean alreadyPrivate = hasBareDirective(directives, "private") || hasBareDirective(directives, "no-store");
        if (!hadPublic && alreadyPrivate) return cacheControl;
        var out = new StringBuilder(alreadyPrivate ? "" : "private");
        for (var d : directives) {
            if (out.length() > 0) out.append(", ");
            out.append(d.text());
        }
        return out.toString();
    }

    /**
     * Every response header that tells a browser, a proxy or a CDN it may store a response.
     * {@link #send} removes them all (names match in any letter case) from responses that must
     * not be shared, then sets the one {@code Cache-Control} it wants.
     */
    private static final Set<String> SHARED_CACHE_HEADERS = sharedCacheHeaders();

    private static Set<String> sharedCacheHeaders() {
        var names = new java.util.TreeSet<String>(Result.ASCII_CASE_INSENSITIVE);
        names.addAll(List.of("Cache-Control", "Expires", "Pragma", "CDN-Cache-Control",
            "Surrogate-Control", "Cloudflare-CDN-Cache-Control", "Vercel-CDN-Cache-Control"));
        return java.util.Collections.unmodifiableSet(names);
    }

    /** Route patterns already warned about by {@link #warnIfGuardedRouteSentPublic}. */
    private final Set<String> warnedPublicGuarded = ConcurrentHashMap.newKeySet();

    /**
     * Dev-mode nudge: a route with access requirements answered with {@code Cache-Control: public}
     * or {@code s-maxage}, so a shared cache may hand one user's response to the next without
     * the requirement running. Caching a successful response is the app's choice (some guarded
     * pages are the same for everyone), so this only warns, once per route.
     */
    private void warnIfGuardedRouteSentPublic(Exchange exchange, Result result) {
        if (!devMode || exchange.match == null) return;
        Route route = exchange.match.route();
        if (route.isFramework() || !route.isGuarded()) return;
        String cacheControl = result.header("Cache-Control");
        if (cacheControl == null) return;
        var names = cacheDirectiveNames(cacheControl);
        if (!names.contains("public") && !names.contains("s-maxage")) return;
        String key = route.method() + " " + route.pattern();
        if (!warnedPublicGuarded.add(key)) return;
        Log.warn(key + " has access requirements (" + route.accessLabel() + ") but its response was sent "
            + "Cache-Control: " + cacheControl + ". A shared cache (CDN, reverse proxy) may store it and "
            + "serve it to other users without the requirement running. Use \"private\" or \"no-store\" "
            + "unless the response is the same for everyone who may see it. Logged once per route.");
    }

    /** Attach the Set-Cookie for a modified session to a Result; no-op otherwise. */
    private void attachSessionCookie(Result result, Session session, CookieSpec cookieSpec) {
        if (session == null || !session.isModified() || sessionSecret == null) return;
        session.maxAgeSeconds(sessionMaxAgeSeconds());
        if (sessionOptions != null && sessionOptions.absoluteMaxAge() != null) {
            session.absoluteMaxAgeSeconds(sessionOptions.absoluteMaxAge().getSeconds());
        }
        String cookieValue = session.toCookie(sessionSecret);
        if (sessionOptions != null) {
            result.header("Set-Cookie", sessionOptions.buildSetCookie(cookieValue, cookieSpec.secure(), cookieSpec.name()));
        } else {
            // Fallback for backward compatibility
            result.header("Set-Cookie",
                "brace_session=" + cookieValue + "; Path=/; HttpOnly; SameSite=Lax");
        }
        // A response carrying a session cookie is per-user by definition. Without this,
        // a response with no caching headers (e.g. a static file under a lastSeen-touch
        // middleware) is heuristically cacheable, and a force-cache proxy would replay
        // user A's Set-Cookie to everyone. An explicit Cache-Control wins, except "public": a
        // shared cache may store that (a fingerprinted static file is public, immutable), and
        // with it this user's session cookie, so it becomes "private". Result matches header
        // names case-insensitively, so a middleware's "cache-control" is this same header (it
        // used to be a second map entry that this lookup missed and the wire sent).
        // "public" is not the only way in: "s-maxage=600", or a bare "max-age=600", also lets a
        // shared cache store the response, so "private" is added whenever the value has neither
        // "private" nor "no-store". The handler's other directives are kept. The value is parsed
        // into directives (M3 final review), so a quoted argument that contains one of those
        // words is not taken for the directive.
        String cacheControl = result.header("Cache-Control");
        String rewritten = privateCacheControl(cacheControl);
        if (!rewritten.equals(cacheControl)) result.header("Cache-Control", rewritten);
    }

    private String parseCookieValue(String cookieHeader, String name) {
        if (cookieHeader == null || cookieHeader.isEmpty()) return null;
        for (String part : cookieHeader.split(";")) {
            String trimmed = part.strip();
            if (trimmed.startsWith(name + "=")) {
                return trimmed.substring(name.length() + 1);
            }
        }
        return null;
    }

    private String stackTraceToString(Throwable t) {
        var sw = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(sw));
        return sw.toString();
    }

    /**
     * Snapshot the request headers as a redacted JSON object for the error record.
     * {@link Redactor#redactHeaders}: sensitive names (authorization, cookie, …) become
     * [REDACTED]; URL-valued headers (Referer, Origin, X-Original-URL, …) have their path and
     * query redacted; other free-form values get the value-shaped pass (JWTs, high-entropy
     * tokens, M6). Returns null if there are no headers or serialization fails.
     */
    private static String captureRedactedHeaders(org.eclipse.jetty.server.Request request) {
        try {
            var headers = new LinkedHashMap<String, Object>();
            for (var field : request.getHeaders()) {
                headers.put(field.getName(), field.getValue());
            }
            if (headers.isEmpty()) return null;
            return Json.mapper().writeValueAsString(Redactor.redactHeaders(headers));
        } catch (Exception e) {
            return null;
        }
    }

    private Map<String, String> parseQuery(String query) {
        // Single pair parser for query strings and form bodies — see Request.scanPairs.
        return Request.parseSingleValues(query, true);
    }

    /**
     * Initial buffer size for the body read: the declared Content-Length when known (clamped to
     * 64KB so a lying client can't make us pre-allocate megabytes), 8KB when unknown (chunked or
     * malformed length). Before H2 this was a flat 64KB per request.
     */
    private static int bodyBufferSize(long declaredLength) {
        if (declaredLength > 0) {
            return (int) Math.min(declaredLength, 64 * 1024);
        }
        return 8192;
    }

    /**
     * Reads the request body up to {@code limit} bytes, returning the raw bytes.
     * Returns {@code null} if the body exceeds the limit (caller should send 413).
     * Reads incrementally via an InputStream so chunked/absent-length bodies are
     * bounded too — we never buffer more than {@code limit + 1} bytes.
     */
    private static byte[] readBoundedBody(org.eclipse.jetty.server.Request jettyRequest, long limit,
                                          int initialCapacity) throws java.io.IOException {
        try (var in = Content.Source.asInputStream(jettyRequest)) {
            var out = new java.io.ByteArrayOutputStream(initialCapacity);
            byte[] buf = new byte[8192];
            long total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > limit) {
                    return null; // exceeded limit
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    /**
     * Read and parse the request body — multipart or plain — enforcing {@code maxUploadSize}.
     * Invoked lazily through the supplier handed to {@link Request} (M2), so the cost lands only
     * on requests that survive before-middleware, or that need the bytes earlier for a reason.
     *
     * @throws PayloadTooLargeException when the body exceeds the cap (the caller writes the 413)
     */
    private Request.BodyContent readRequestBody(org.eclipse.jetty.server.Request jettyRequest,
                                                Map<String, String> headers) {
        try {
            String requestContentType = headers.getOrDefault("Content-Type", "");
            // Fast-reject on Content-Length before reading any bytes. Hoisted above the multipart
            // branch (it used to sit below it, covering only plain bodies), because an oversized
            // multipart body reached Jetty's own maxLength check instead — and that throws an
            // IllegalStateException, which fell through to the generic 500 handler. So the
            // documented "413 for anything over maxUploadSize" was in fact a 500 for multipart,
            // and every oversized upload recorded a framework error and fed the regression
            // notifier: exactly the error-store flood the PayloadTooLargeException catch was added
            // to prevent, just reached by a different door.
            String contentLengthHeader = headers.get("Content-Length");
            long declaredLength = -1; // -1: header absent or malformed
            if (contentLengthHeader != null) {
                try {
                    declaredLength = Long.parseLong(contentLengthHeader.strip());
                    if (declaredLength > maxUploadSize) {
                        throw new PayloadTooLargeException();
                    }
                } catch (NumberFormatException ignored) {
                    // malformed Content-Length — fall through and let the read cap it
                }
            }
            if (requestContentType.contains("multipart/form-data")) {
                var parsed = parseMultipart(jettyRequest, requestContentType);
                return new Request.BodyContent(parsed.formBody(), parsed.files(), parsed.cleanup());
            }
            // H2: read only when the request declares a body — Content-Length > 0,
            // Transfer-Encoding (chunked has no Content-Length), or a malformed Content-Length
            // (read defensively; the bounded read caps it). Keyed on declared content, not the
            // method, so a GET that carries a body is still read. Bodyless requests — every GET —
            // used to allocate a 64KB buffer here.
            boolean declaresBody = declaredLength > 0
                || (contentLengthHeader != null && declaredLength == -1)
                || headers.containsKey("Transfer-Encoding");
            if (!declaresBody) {
                return new Request.BodyContent("", Map.of());
            }
            plainBodyReads.increment();
            // Bounded incremental read: cap at maxUploadSize bytes regardless of Content-Length
            // (which clients can lie about or omit for chunked bodies). Read maxUploadSize+1
            // bytes: if we get more than maxUploadSize the body is too large.
            byte[] bodyBytes = readBoundedBody(jettyRequest, maxUploadSize, bodyBufferSize(declaredLength));
            if (bodyBytes == null) {
                throw new PayloadTooLargeException();
            }
            return new Request.BodyContent(new String(bodyBytes, StandardCharsets.UTF_8), Map.of());
        } catch (PayloadTooLargeException e) {
            throw e;
        } catch (Exception e) {
            if (isSizeViolation(e)) throw new PayloadTooLargeException();
            // A body the client broke (cut short, bad chunk framing) is a 400 that records no
            // error, like a bad percent-escape: as a 500, any client could file a framework error
            // on every path just by sending a GET with a truncated body.
            if (isClientBodyFailure(e)) throw new MalformedRequestException("Malformed or incomplete request body", e);
            throw new RuntimeException("Failed to read request body", e);
        }
    }

    /**
     * Whether a body-read failure is the client's doing: Jetty reports a body that ended early
     * as an {@link org.eclipse.jetty.io.EofException} ({@code HttpEofException: Early EOF}), and
     * bad framing as an {@link org.eclipse.jetty.http.HttpException} with a 4xx code
     * ({@code BadMessageException}). Anything else (a multipart spill that can't write to disk)
     * stays a 500.
     */
    static boolean isClientBodyFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof org.eclipse.jetty.io.EofException) return true;
            if (t instanceof org.eclipse.jetty.http.HttpException he) {
                int code = he.getCode();
                if (code >= 400 && code < 500) return true;
            }
        }
        return false;
    }

    /**
     * Whether an exception from multipart parsing is Jetty reporting a size cap, which is a 413
     * rather than a 500.
     *
     * <p>The Content-Length fast-reject above catches the ordinary case — browsers always send a
     * length for multipart — so this is the backstop for a chunked body that declares no length and
     * only reveals its size as it arrives. Jetty signals all three of its caps with a plain
     * {@link IllegalStateException} ({@code MultiPartFormData.Parser}), so the message is the only
     * discriminator available; blanket-mapping every IllegalStateException here would swallow
     * genuine framework faults as client errors.
     *
     * <p>Matching on a message is fragile across a Jetty upgrade, but it fails in the safe
     * direction — a changed message reverts to today's 500 rather than mis-classifying something —
     * and {@code UploadSpillTest} pins the behavior so the upgrade fails loudly instead of quietly.
     */
    private static boolean isSizeViolation(Throwable e) {
        for (Throwable t = e; t != null && t != t.getCause(); t = t.getCause()) {
            if (t instanceof IllegalStateException && t.getMessage() != null
                    && (t.getMessage().startsWith("max length exceeded")
                        || t.getMessage().startsWith("max file size exceeded")
                        || t.getMessage().startsWith("max memory file size exceeded"))) {
                return true;
            }
        }
        return false;
    }

    private record MultipartResult(String formBody, Map<String, List<UploadedFile>> files,
                                   java.io.Closeable cleanup) {}

    private MultipartResult parseMultipart(org.eclipse.jetty.server.Request jettyRequest, String contentType) throws Exception {
        String boundary = null;
        for (String part : contentType.split(";")) {
            String trimmed = part.strip();
            if (trimmed.startsWith("boundary=")) {
                boundary = trimmed.substring("boundary=".length()).strip();
                if (boundary.startsWith("\"") && boundary.endsWith("\"")) {
                    boundary = boundary.substring(1, boundary.length() - 1);
                }
                break;
            }
        }
        if (boundary == null) {
            return new MultipartResult("", Map.of(), null);
        }

        var parser = new MultiPartFormData.Parser(boundary);
        parser.setMaxLength(maxUploadSize);
        // Parts above the threshold spill to a temp file instead of living in the heap for the
        // duration of the request. This used to be setMaxMemoryFileSize(-1) — "unlimited memory
        // file size" — which meant a maxUploadSize-sized heap allocation per in-flight upload, on
        // virtual threads with nothing bounding in-flight concurrency.
        parser.setFilesDirectory(uploadTempDir);
        parser.setMaxMemoryFileSize(uploadMemoryThreshold);
        // Without this, Jetty treats the threshold as a hard *limit* for parts that have no
        // filename — an ordinary form field over the threshold fails the request with "max memory
        // file size exceeded" rather than spilling. Large text fields are legitimate, so let them
        // spill too. Brace still classifies file-vs-field by getFileName(), not by storage.
        parser.setUseFilesForPartsWithoutFileName(true);

        MultiPartFormData.Parts parts = parser.parse(jettyRequest).join();

        // M1: append pairs straight to the encoded body instead of collapsing them through a
        // Map<String,String> first. A repeated field — a checkbox group, a <select multiple> —
        // used to keep only its LAST value here, so the same submission yielded one value as
        // multipart and all of them as x-www-form-urlencoded. The single-value view downstream
        // (Request.parseSingleValues) still does last-wins, so formParam(name) is unchanged.
        var formBody = new StringBuilder();
        var files = new LinkedHashMap<String, List<UploadedFile>>();

        // NOTE: parts are deliberately NOT closed here. Closing a part deletes the temp file
        // behind it, and the UploadedFiles built below are handed to the handler — closing at the
        // end of parsing would hand out uploads whose bytes had already been deleted. The Parts
        // handle is returned as the request's cleanup token and closed by handle()'s finally.
        boolean ok = false;
        try {
            for (var part : parts) {
                String name = part.getName();
                String fileName = part.getFileName();

                if (fileName != null) {
                    String partContentType = "application/octet-stream";
                    HttpField ctField = part.getHeaders().getField("Content-Type");
                    if (ctField != null) {
                        partContentType = ctField.getValue();
                    }
                    long size = part.getLength();
                    if (size < 0) {
                        // Length is only unknown for sources that can't report one; fall back to
                        // draining once so size() stays truthful rather than negative.
                        try (var in = Content.Source.asInputStream(part.newContentSource())) {
                            size = in.transferTo(java.io.OutputStream.nullOutputStream());
                        }
                    }
                    var uploaded = new UploadedFile(part, fileName, partContentType, size);
                    files.computeIfAbsent(name, k -> new ArrayList<>()).add(uploaded);
                } else {
                    if (!formBody.isEmpty()) formBody.append('&');
                    formBody.append(java.net.URLEncoder.encode(name, StandardCharsets.UTF_8));
                    formBody.append('=');
                    formBody.append(java.net.URLEncoder.encode(
                        part.getContentAsString(StandardCharsets.UTF_8), StandardCharsets.UTF_8));
                }
            }
            ok = true;
        } finally {
            // Only on the failure path: nothing downstream will ever get the cleanup handle, so
            // release here rather than leaking every temp file this request spilled.
            if (!ok) parts.close();
        }

        return new MultipartResult(formBody.toString(), files, parts);
    }

    /**
     * Creates the upload spill directory with owner-only permissions, and sweeps orphans left by a
     * previous process.
     *
     * <p>Jetty creates the individual temp files with {@code Files.createTempFile}, which is
     * owner-only on POSIX, but it creates the <em>directory</em> with a plain
     * {@code createDirectories} under the ambient umask. Uploaded content is untrusted and may be
     * sensitive, so the directory is created here instead, with 700.
     *
     * <p>The sweep exists because a hard kill (SIGKILL, OOM, container eviction) skips every
     * cleanup path there is. Files older than {@link #UPLOAD_ORPHAN_AGE_MS} are from a dead
     * process by definition — a live request cannot outlive {@code maxUploadSize} bytes by hours.
     */
    static void prepareUploadTempDir(Path dir) {
        try {
            if (!Files.exists(dir)) {
                try {
                    var ownerOnly = java.nio.file.attribute.PosixFilePermissions.fromString("rwx------");
                    Files.createDirectories(dir,
                        java.nio.file.attribute.PosixFilePermissions.asFileAttribute(ownerOnly));
                } catch (UnsupportedOperationException e) {
                    Files.createDirectories(dir); // non-POSIX filesystem
                }
            }
            sweepOrphanedUploads(dir);
        } catch (Exception e) {
            throw new RuntimeException("Failed to prepare upload temp directory: " + dir, e);
        }
    }

    /** Age past which a spilled upload can only belong to a process that is no longer running. */
    static final long UPLOAD_ORPHAN_AGE_MS = 6 * 60 * 60 * 1000L;

    static void sweepOrphanedUploads(Path dir) {
        long cutoff = System.currentTimeMillis() - UPLOAD_ORPHAN_AGE_MS;
        int swept = 0;
        // Depth 1 and no symlink following: this walks a directory of untrusted-content temp files,
        // and a symlink planted in it must not turn the sweep into an arbitrary-delete primitive.
        try (var entries = Files.newDirectoryStream(dir)) {
            for (var entry : entries) {
                try {
                    var attrs = Files.readAttributes(entry, BasicFileAttributes.class,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS);
                    if (!attrs.isRegularFile()) continue;
                    if (attrs.lastModifiedTime().toMillis() > cutoff) continue;
                    Files.deleteIfExists(entry);
                    swept++;
                } catch (Exception ignored) {
                    // Racing with another instance sharing the directory, or a permissions issue.
                }
            }
        } catch (Exception e) {
            Log.warn("upload temp sweep failed for " + dir + ": " + Redactor.redactMessage(e.toString()));
            return;
        }
        if (swept > 0) {
            Log.event("brace.uploads.sweep", Map.of("directory", dir.toString(), "deleted", swept));
        }
    }
}
