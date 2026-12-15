# module-console: working on this module

Read the root [AGENTS.md](../AGENTS.md) first. This file is about *changing*
`module-console`; how to *use* it lives in [README.md](README.md).

**Scope:** `ConsoleFiles` (what is read and served), `ConsoleController` (the JSON API), `ConsoleGuardFilter`
(method, host and headers), `ConsoleApplication` (the launcher) and the page under
`src/main/resources/io/testforge/console/ui`. Spec: [issue #187](https://github.com/MickeyOrlov/TestForge/issues/187).

**May depend on:** nothing but Spring Boot web and Jackson — not even `core`. Other modules' reports are
read as plain JSON from files, never through their classes: a module that is not used leaves its view empty.

## Invariants (do not break)

- An API answer is a report file as its module wrote it, or a listing of files. The page may add up what it
  shows, never invent a number: a derived value (the mean of a history entry's scores) is labelled as such.
- Read-only until the decisions step: no endpoint writes, no method but `GET` / `HEAD` passes the guard.
- A file is served only through a manifest entry, resolved with links followed inside its run directory or,
  by `location`, inside the project. Never by a path taken from the request. Never HTML.
- No request leaves loopback: no CDN, font or script from elsewhere; the CSP in `ConsoleGuardFilter` says so.
- Text from a report reaches the page through `textContent` or an SVG attribute, never `innerHTML`.
- Off unless `forge.console.enabled` and a servlet web application: a test context with the module stays
  unchanged.

## Checks

`ConsoleFilesTest` (what is and is not served, ordering), `ConsoleApiTest` (the API, the guard, the page, the
auto-configuration being off elsewhere). `ui/history.js` holds the History and Compare counts as pure
functions with no DOM: run them in node against real history entries after changing them. `node --check` the
page scripts after editing them; draw every view
against a real run directory before calling a change to the page done.
