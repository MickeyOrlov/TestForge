# Can a second user change the first user's objects?

`forge isolation` is the write companion of the read-only
[access scenario](scenarios.md#check-that-one-user-cannot-read-another-users-objects). The first user owns the
objects whose ids you supply; the second user tries every documented write on them. The first user reads each
object before and after, so a change is proven, not guessed. Nothing is synthesised: a PUT/PATCH body is the
object's own current state with one string field marked, so it always matches the schema. No JDK.

```sh
export TESTFORGE_HEADER_OWNER="Bearer $OWNER_TOKEN"
export TESTFORGE_HEADER_OTHER="Bearer $OTHER_TOKEN"
./.testforge/forge isolation --port 8000 \
  --owner Authorization=TESTFORGE_HEADER_OWNER \
  --other Authorization=TESTFORGE_HEADER_OTHER \
  --param vessel_call_id=<an id the first user owns> --out qa-isolation
```

Without `--write` this only prints the writes it would send (`PLAN`); it sends nothing. Add `--write` to run
them against a **disposable** service: the second user's requests change and delete data on purpose.

| Option | Meaning |
|---|---|
| `--owner NAME=TESTFORGE_HEADER_VAR` | First user's header, value from an environment variable. Repeatable. |
| `--other NAME=TESTFORGE_HEADER_VAR` | Second user's header. Repeatable. |
| `--param NAME=VALUE` | An object id the first user owns. An operation is probed only when every id in its path is given. |
| `--spec`, `--base-path` | OpenAPI file or URL path (default `/openapi.json`); prefix before the paths (default from `servers`). |
| `--write` | Actually send the writes. Omit for a dry run. |
| `--timeout` | Seconds per request. |

## Read the result

`FAILED` means the second user changed or deleted at least one of the first user's objects. `PASSED` means
every write was refused. `NOT_MEASURED` means nothing was proven — usually the second user's credentials were
rejected (401 everywhere) or no object could be read.

- `open`: each proven break, with the second user's request to repeat and why it counts (a DELETE the owner
  then reads as 404; a PUT whose marked field appears in the owner's object afterwards).
- `denied`: the writes the service refused (403/404/405) — the good case.
- `notProven`: 401 (credentials not accepted), 400/422 (body rejected, not the identity), or a PUT/PATCH on an
  object that could not be read and has no example body.

## What it does and does not do

- It works on facts you give: the two users' tokens and the ids of the first user's objects. It does not
  create objects or guess ids — pass ids the first user really owns.
- It covers same-level cross-tenant isolation (two users of the same role, different owners), which a
  privilege-escalation matrix does not test.
- `DELETE` runs last, so an earlier probe still sees the object. A proven break still changes the stand's data.
- For reading another user's object, use the access scenario; this command is only about writes.
