# cider-ci-mcp

MCP server (stdio) for the Cider-CI v6 API, written in Babashka. No dependencies beyond `bb`.

## Tools

Read: `list_projects`, `get_project`, `list_jobs`, `commit_jobs`, `get_job`, `get_task`, `get_trial`, `get_script_output`

Write: `create_job`, `abort_job`, `retry_job`, `retry_task`

`list_jobs` and `commit_jobs` return compact jobs; pass `full: true` for the unabridged response. `list_jobs` pages by 25 (`page`).

## Token

On the first tool call the server reads `CI_TOKEN` (API token with read and write scope) with
`op environment secret get` from the 1Password Environment `DEV` (override with
`CIDER_CI_OP_ENVIRONMENT`), and keeps it in memory only: no file, no process env.
If `op` fails, the next tool call retries.

Requires the 1Password desktop app with Settings → Developer → "Integrate with 1Password CLI" turned on.
Set `OP_ACCOUNT` if you have several 1Password accounts.

## Setup

```sh
claude mcp add -s user cider-ci -- ~/src/misc/cider-ci-mcp/bin/cider-ci-mcp
```

`CIDER_CI_URL` overrides the default base URL `https://ci.zhdk.cider-ci.com`.

## Manual run

```sh
CI_TOKEN=… bb serve
```
