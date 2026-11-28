# Server Tool

A tool the brain itself runs — an MCP server, a REST API, a mail
account, a script. The document you have open *is* the tool: one file
under `_vance/server-tools/<name>.yaml`, the file name is the tool name.
A document elsewhere is a draft; the banner at the top says so.

## Connect an MCP server

1. **Type** `mcp_server`, then the server form: transport (HTTP or a
   local process), the server URL (`https://…/mcp`) and how it
   authenticates.
   - **None**, a **bearer token**, an **API key** or **basic**
     authentication.
   **JSON** shows the raw parameters, including keys the form does not
   know.
2. Switch **Enabled** on and **Apply**. A new tool starts disabled, so a
   half-configured server never reaches the model.
3. **Test** lists the server's tools as you see them. Switch off tools
   the model should not use and apply again.

The test works on the **saved** tool — apply your changes first.

## Other types

Every other type takes its parameters as JSON; the parameter schema of
the type is shown below the editor. **Pack** sets defaults for tools that
expand into many sub-tools (REST API, MCP server): deferred loading and
switched-off sub-tools. **Labels** let recipes address a group of tools;
the **prompt hint** is added to the system prompt on turns where the tool
is reachable.

## Secrets

Do not type tokens or passwords into the form — store them as a setting
and reference them, e.g. `{{secret:tenant:example.token}}`.
