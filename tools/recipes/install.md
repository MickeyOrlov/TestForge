# Connect TestForge to an application

## One-command installation

Run this from the application root with curl and Python 3.9+ on Linux or macOS.

```sh
curl -qfsSL --proto '=https' https://github.com/MickeyOrlov/TestForge/releases/download/installer-v1.1.0/install.py | python3 -I -
```

This runs the [installer script](https://github.com/MickeyOrlov/TestForge/releases/download/installer-v1.1.0/install.py)
from the pinned release. It downloads the archive into a temporary directory,
checks the SHA-256 embedded in the script and runs it. Only use this command
if you trust the release. For an existing installation append `--update`
after the final dash. See below for offline installation and runtime locations.

## Install from one file

Save the trusted TestForge.pyz installer in Downloads. From an existing
application directory on Linux or macOS with Python 3.9+, run

```sh
python3 ~/Downloads/TestForge.pyz
```

Alternatively pass the application directory as the first argument.
The installer needs no Git, pip, network or administrator access. It extracts
a shared runtime under `$XDG_DATA_HOME/testforge/versions` (default
`~/.local/share/testforge/versions`). Pass `--prefix /absolute/path` to choose
a different location. Projects using the same bundle share the extracted
files. The installer itself can be moved or deleted after installation.

Only run a trusted installer. If you have the companion checksum from a trusted
source, run `shasum -a 256 -c TestForge.pyz.sha256` in the download directory
before installation. The internal hashes check runtime files on installation.
They do not authenticate the publisher.

To update one application, run the new file with `--update` in that application.
Existing projects keep their previous runtime until updated individually.
Use `--agent` to select destinations as described below. An existing
`TESTFORGE_HOME` overrides the project's runtime path. Unset it to use the bundle.

## Keep the runtime in the project

Run the following command from the application root.

```sh
curl -qfsSL --proto '=https' https://github.com/MickeyOrlov/TestForge/releases/download/installer-v1.1.0/install.py | python3 -I - --local
```

For offline installation run `python3 TestForge.pyz --local`.
From a developer Git checkout run `./forge install ../my-app --local` to
package committed HEAD. The project keeps a movable relative binding and
an ignored runtime under .testforge/local/versions. This affects TestForge
files only. Gradle and browser caches retain their own settings. Unset
TESTFORGE_HOME to use the project binding. Use --update to switch locations.

## Install from a developer checkout

If you already maintain a TestForge checkout, run this from its root instead.

```sh
./forge install ../my-app
```

## Use the installed launcher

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
| `.testforge/local/checkout.json` | Machine-specific runtime path. Keep this file local. |

Review the files before committing the launcher, skills, checksums and ignore
rule. On another machine rerun the installer, use a trusted checkout, or set
`TESTFORGE_HOME` to its absolute path. This variable overrides the local binding.
The runtime must remain available. Pin it to a reviewed revision for repeatable
runs. Changes to shared engine code take effect immediately.

A repeat install with identical files returns an empty `changed` array.
Use `--update` to relink a moved checkout or refresh unchanged generated files.
Review conflicts manually. Symlinks within destination paths and edits to
the generated skill or launcher stop installation before writing files.
Installation never edits AGENTS.md, CLAUDE.md or Cursor rules.


## Build a distribution

From a developer checkout run `python3 tools/distribution/build.py` to create
`build/dist/TestForge.pyz` and its SHA-256 file. Pass `--tag installer-vX.Y.Z` to also generate install.py with the archive checksum.
Upload all three assets together under that exact tag. Only committed inputs from HEAD
are packaged. Git is required for packaging. Test the installer with
`python3 tools/distribution/test_installer.py`. For a release, also run
`./.testforge/forge ci --quick` from a fresh application after installation.
