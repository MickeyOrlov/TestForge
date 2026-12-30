# Find defects in a local API

`forge fuzz` runs [Schemathesis](https://schemathesis.readthedocs.io/), which generates the requests and judges the
answers. TestForge installs the tested release, protects the session and the credentials, and groups the failures by
probable cause. It needs an OpenAPI 3 document and a service on 127.0.0.1. No JDK.

```sh
./.testforge/forge fuzz --port 8000
```

With a user and real data:

```sh
export TESTFORGE_HEADER_AUTH="Bearer $TOKEN"
./.testforge/forge fuzz --port 8000 --header Authorization=TESTFORGE_HEADER_AUTH \
  --param order_id=6f1c --param user_id=42 --out qa-fuzz-user
```

| Option | Meaning |
|---|---|
| `--spec` | OpenAPI file, JSON or YAML, or a URL path. Default: `/openapi.json` of the service. |
| `--base-path` | Prefix before the documented paths. Default: the path of `servers[0].url`. |
| `--header NAME=TESTFORGE_HEADER_VAR` | Header value from an environment variable. Repeatable. |
| `--param NAME=VALUE` | A real value for a parameter. Without real ids most `/{id}` operations only answer 404. |
| `--write` | Also send POST, PUT, PATCH and DELETE. This changes data: use a disposable stand. |
| `--exclude TEXT` | Leave out operations whose method and path contain the text. |
| `--examples`, `--seed`, `--timeout`, `--rate 100/m` | Cases per operation, reproducibility, seconds, request limit. |

Schemathesis is taken from PATH when it is release 4.24.3. Otherwise it is installed once into the user cache with uv,
or with pip when uv is absent and Python 3.10+ is present.

## Read the result

`FAILED` means likely defects, `PASSED` means none among the operations that answered. `NOT_MEASURED` means that nothing
answered 2xx or the run stopped early.

- `defects`: one entry per cause, with a request to repeat. Repeat it before you report it.
- `review`: incomplete documentation and input rules, for example undocumented 403.
- `unreached`: operations that never answered 2xx. Little was tested there: add credentials or a real id.
- `notSent`: `write` without `--write`, `session` for calls that would end the session or lock the account.
- `report.md` lists every operation. `report.json` holds the same for tools.

## What it does not do

- It works as one user. It does not find a user who can read or change another user's data. For reading use
  [the access scenario](scenarios.md#check-that-one-user-cannot-read-another-users-objects).
- Operations are grouped by check, status and the input Schemathesis kept after shrinking. Several request-body
  failures under one cause can still be different defects.
- Logout, login and password calls are recognised by name. Add `--exclude` for others that end a session.
- Bodies in the reports are generated, but a secret in a path or query parameter is not masked. Keep the output private.
