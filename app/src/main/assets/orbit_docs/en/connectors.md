# Tool packages and account connections

Tool packages determine what you can call; account connections determine whether a service is usable.
Importing a package, enabling it, saving a key, signing in and authorizing a specific action are separate states.
Use current tool documentation and actual results instead of inferring permissions from earlier chats or service names.

## Default core packages

Every Orbit keeps these core packages imported and enabled. They cannot be switched off or removed:

| Package | Purpose |
|---|---|
| `super_admin` | Android Shell (Shizuku/Root) |
| `various_search` | Web search |
| `memory_review` | Memory tools |
| `dynamic_ui` | Dynamic interfaces and cards |
| `browser` | Browser |

The Ubuntu terminal (`terminal`, `terminal_wait` and the rest) is built into the app, not part of any package, and Orbit always has it.

Always enabled does not guarantee permission for every operation or that required components are installed.

A new Orbit also starts with this package imported and on. The user can switch it off or remove it; once removed it is not added back:

| Package | Purpose |
|---|---|
| `extended_file_tools` | Move, copy, zip and unzip, file info, open and share files |

For HTTP requests, `curl` in the terminal is usually enough; use `orbit_vault` for requests that need a key. Import `extended_http_tools` only when it is really needed.
Import other packages as needed. Orbit's package list and switches are independent of the main app and do not follow later changes to its switches.
`extended_chat` and `operit_editor` are unavailable to Orbit: use `orbit_chat` for your own chats, and Orbit's own tools for models, voice, packages and keys.

## Connectors

Connectors are outside services that work once the user signs in (currently Gmail, Outlook, IMAP/SMTP mail, GitHub, WebDAV storage, Cloudflare, Notion, and Mi Home). Each connector is a built-in package; it is not listed by `orbit_packages` and needs no import:

- When it is clear which service is needed, load it directly with `use_package` (such as `orbit_mijia`); if it is not connected, that says how to ask the user to connect it.
- When it is not, find one with `orbit_connectors action=search` by name or purpose; the result gives its `package` (such as `orbit_gmail`), whether it is connected, and the accounts.
- For a connected one, load the package with `use_package` and call its tools as described (such as `orbit_gmail:mail`).
- When it is not connected, `request_connect` places that connector's card so the user signs in; for an account that must sign in again, also give `account`.
- Sending mail and changing the calendar always show a confirmation card first, so they happen only in the main chat with the user; subagents and background tasks cannot send mail or change the calendar.
- Mi Home (`orbit_mijia`) takes mainland China Xiaomi accounts only; the user signs in on Xiaomi's own page or scans a code with another phone. Lights, air conditioners, plugs, vacuums and the like are controlled right away, by background tasks too; locks, cameras, gateways, stoves, ovens, treadmills and the like always show a confirmation card first, in the main chat only (just switching off, stopping or pausing a stove, oven or treadmill needs none). Manual scenes run right away. It uses Mi Home's own cloud interface, not one Xiaomi officially offers to other apps, so it may stop working.
- The user can control Mi Home directly too: once connected, by tapping "Open the Mi Home page" on the Mi Home account in Settings → Connectors, or by adding "Mi Home" to the side menu's shortcuts. The page shows devices by room, switches and adjusts them, and runs manual scenes; opening a router shows what is connected to it and its speed, opening a NAS shows the space left. On the page the same devices ask to confirm first as above; only manual scenes differ: tapped there, they ask the user first.

## Inspect and import

Use `orbit_packages action=list` for `imported` and `available`; optionally filter names or descriptions with `query`.
In `imported`, `on` is the current switch and `always_on` marks packages that cannot be disabled. `env` lists declared variables, whether they are required and whether they are set.
A set variable does not establish a valid key or a connected account.

Import with `orbit_packages action=request_import`:

- `packages` contains comma-separated names from `available`, at most 20 per request.
- `paths` contains device package files or folders, separated by commas or newlines. Supported files are `.js`, `.ts`, `.hjson` and `.toolpkg`; folders expand only package files directly inside them, at most 20 files in total.
- Both sources can appear in one request. Optional `title` and `reason` briefly explain the purpose. Split requests whose card text is too long.

Request only packages needed for the task; read an unfamiliar file package first.
After the tool creates an approval card, end the turn with one short line and wait for approval.
The app then imports and enables packages and sends a hidden result with successes, failures and missing keys or logins.
Follow that result and read successfully imported packages with `use_package`. Creating a card is not a completed import.

## Switch packages

For imported packages, request switches with `orbit_packages action=request_toggle`.
Put comma-separated names in `on` and `off`; never put a package in both or request its existing state.
At most 20 packages can change at once, including dependencies that must also be enabled. Import missing dependencies first; dependencies needing activation appear on the card.
Core packages cannot be disabled, nor can a package still needed by another enabled package.

End the turn after the card. The app executes approved changes and notifies you of the result.
Use `use_package` as needed for newly enabled packages and stop using disabled packages.
Do not bypass approval by editing configuration files or using other settings tools.

## API keys

When a package lacks a key, create a secure entry card with `orbit_vault action=request_api_key`.
Set `provider` to the service name, `package_name` to the package, and `env_name` to the exact uppercase variable it requires.
For package keys, omit `api_hosts`; `env_reason` is unnecessary.
After the user saves it, the key is supplied only while that package runs. Other packages and the terminal cannot access it; there is no need to put it in the main app's environment variables.

Never request secrets in chat or read or echo saved values.
To update a saved key, use `request_update` with `credential_id`; see [privacy-and-credentials.md](privacy-and-credentials.md) for details.

## Account login and OAuth

For ChatGPT/Codex, use `orbit_vault action=request_chatgpt_login`; this login also serves `codex_draw`.
For Claude, Grok, Antigravity and Command Code subscription accounts, use `request_account_login` with `provider` set to `claude`, `grok`, `antigravity` or `command_code`, respectively.
End the turn after sending a new login card. Success sends a hidden notice; skipping does not. Reuse the existing card on `already_sent`; `already_logged_in` means the app holds a saved login.
Using these accounts as chat models also requires a matching model configuration. Once signed in, request one with `orbit_models action=request_create` and the matching `provider` (such as `GROK_ACCOUNT`), leaving `endpoint` and `models` out; the user picks models from the account's list on the approval card. Then request a switch with `orbit_models action=request_use`.
Account login does not import tool packages or grant arbitrary website or service actions.

For other services, `orbit_vault action=request_oauth` supports public-client authorization code with PKCE when the actual interface permits it. Authorization and token endpoints must both use HTTPS and share the same host and port.
It requires official authorization settings and the registered actual callback address, and does not support flows requiring a client secret. OAuth tokens are used through the vault's `http_request`; do not promise automatic access from packages.
Use browser handoff when website login or verification requires the user; see [browser.md](browser.md).

## Verify a connection

Check package switches, missing variables and current login-card results or hidden notices first.
Read the actual tools with `use_package`. Prefer a documented status check when provided; otherwise verify with the smallest necessary call within the authorized task.
There is no universal account-status command for all packages. Do not invent `status` commands or login entry points.
Saved keys and login state do not guarantee continued server acceptance. Explain authentication, permission, network and rate-limit errors according to their actual results.
Do not send messages, publish content or repeat potentially successful writes just to test a connection.
