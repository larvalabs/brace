# Migrating from Brace 0.1.11 → 0.1.12

This release has no breaking changes.

## A broken request body is a 400, not a 500

A request whose body the client breaks (it ends before the declared `Content-Length`, or its
chunked framing is invalid) used to answer 500 and record a framework error,
`RuntimeException: Failed to read request body`. Any client could file one on any path, and
each fed the error store and the regression notifier. It now answers 400 and records nothing,
like a bad percent-escape. Other body-read failures (a multipart spill that can't write to
disk) are still a 500.

Nothing to change in apps. Resolve any open `Failed to read request body` errors after
upgrading.
