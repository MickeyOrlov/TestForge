# Connect TestForge to an application

Keep one trusted TestForge checkout on the machine. From its root, run one
command for each existing application directory on Linux or macOS with
Python 3.9+.

```sh
./forge install ../my-app
```

This creates a launcher and project skills. It does not download tools, start
a service, run a test or edit existing agent instructions. The application
keeps its own build system. TestForge runs JUnit consumers separately using
its Gradle wrapper and JDK 21. The first build may download dependencies.

From the application root, try a read-only task lookup.

```sh
./.testforge/forge find "проверить авторизацию API" --starter
./.testforge/forge doctor auth
```

Ask the agent to use the testforge skill. For a first check without a running
application, put a JSON Schema and a sample payload in the application folder.

```sh
./.testforge/forge plan contract --schema schema.json --payload payload.json
./.testforge/forge run contract --schema schema.json --payload payload.json --out qa-contract
```

The check uses the files you supply. Keep private inputs and reports out of
version control. Use `init` for several checks and `inspect` only when stack
hints are useful.

## Scope and updates

```sh
# From TestForge
./forge install ../my-app --dry-run
./forge install ../my-app --agent codex --agent claude
./forge install ../my-app --update
```

Default installation writes two copies of the same skill. [Codex](https://developers.openai.com/codex/skills/)
and [Cursor](https://cursor.com/docs/context/skills) share
`.agents/skills/testforge/SKILL.md`. [Claude Code](https://code.claude.com/docs/en/skills)
uses `.claude/skills/testforge/SKILL.md`. Use `--agent codex`, `--agent cursor`
or `--agent claude` to select destinations. Selection controls which files
are written. Other clients can read shared directories. It never removes
previously installed files.

The files below support sharing one application repository across machines.

| File | Purpose |
| --- | --- |
| `.testforge/forge` | Python launcher. Keeps the caller's working directory. |
| `.testforge/install.json` | Generated checksums for detecting edited launchers and skills. |
| `.testforge/local/.gitignore` | Excludes the local checkout binding. |
| `.testforge/local/checkout.json` | Machine-specific path. Keep this file local. |

Review the files before committing the launcher, skills, checksums and ignore
rule. On another machine run install from a trusted checkout, or set
`TESTFORGE_HOME` to its absolute path. This variable overrides the local binding.
The checkout must remain available. Pin it to a reviewed revision for repeatable
runs. Changes to shared engine code take effect immediately.

A repeat install with identical files returns an empty `changed` array.
Use `--update` to relink a moved checkout or refresh unchanged generated files.
Review conflicts manually. Symlinks within destination paths and edits to
the generated skill or launcher stop installation before writing files.
Installation never edits AGENTS.md, CLAUDE.md or Cursor rules.
