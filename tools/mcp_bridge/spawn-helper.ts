import * as path from 'path';
import * as os from 'os';
import { McpServiceInfo } from './index'; // Assuming McpServiceInfo is exported from index.ts
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { SSEClientTransport } from '@modelcontextprotocol/sdk/client/sse.js';
import { StreamableHTTPClientTransport, StreamableHTTPError } from '@modelcontextprotocol/sdk/client/streamableHttp.js';
import { StdioClientTransport, getDefaultEnvironment } from '@modelcontextprotocol/sdk/client/stdio.js';
import { ErrorCode, McpError, type CallToolResult, type Tool } from '@modelcontextprotocol/sdk/types.js';

// The official MCP SDK client, used directly (it was wrapped by the mcp-client package before).
class ExpiredToolSession extends Error {}
class SessionRenewalFailed extends Error {}
class ToolNotSent extends Error {}
type RemoteOptions = { url: string; headers?: Record<string, string>; connectionType?: 'httpStream' | 'sse' };
class BridgeClient {
    private client: Client;
    private remote?: RemoteOptions;
    private renewal?: Promise<void>;

    constructor(private readonly info: { name: string; version: string }) {
        this.client = new Client(info);
    }

    /** A local server started as a child process, talking over stdio. */
    async connectStdio(options: { command: string; args: string[]; cwd: string; env: Record<string, string | undefined> }): Promise<void> {
        const env: Record<string, string> = { ...getDefaultEnvironment() };
        for (const [key, value] of Object.entries(options.env)) {
            if (value !== undefined) env[key] = value;
        }
        await this.client.connect(new StdioClientTransport({
            command: options.command,
            args: options.args,
            cwd: options.cwd,
            env,
        }));
    }

    /** A remote server, over Streamable HTTP or SSE, with optional headers. */
    async connectWithHeaders(options: RemoteOptions): Promise<void> {
        const requestInit = options.headers ? { headers: options.headers } : undefined;
        const transport = options.connectionType === 'sse'
            ? new SSEClientTransport(new URL(options.url), { requestInit })
            : new StreamableHTTPClientTransport(new URL(options.url), { requestInit });
        await this.client.connect(transport);
        this.remote = options;
    }

    /** Every tool, following the server's pages. */
    async getAllTools(): Promise<Tool[]> {
        const tools: Tool[] = [];
        let cursor: string | undefined;
        do {
            const page = await this.client.listTools(cursor ? { cursor } : undefined);
            tools.push(...page.tools);
            cursor = page.nextCursor;
        } while (cursor);
        return tools;
    }

    async callTool(invocation: { name: string; arguments: Record<string, unknown> }): Promise<CallToolResult> {
        if (this.renewal) {
            try { await this.renewal; }
            catch (error) { throw new ToolNotSent(`Reconnect failed before calling tool: ${String(error)}`); }
        }
        const used = this.client;
        const transport = used.transport;
        const sentSession = transport instanceof StreamableHTTPClientTransport && transport.sessionId;
        try {
            return await used.callTool(invocation) as CallToolResult;
        } catch (error) {
            const prefix = 'Error POSTing to endpoint: ';
            if (!sentSession || !this.remote || !(error instanceof StreamableHTTPError) ||
                !error.message.includes(prefix) || (error.code !== 400 && error.code !== 404)) throw error;
            let reason = error.message.slice(error.message.indexOf(prefix) + prefix.length).trim();
            try {
                const reply = JSON.parse(reason);
                if (reply?.error?.code === ErrorCode.MethodNotFound) throw new McpError(ErrorCode.MethodNotFound, reply.error.message);
                reason = typeof reply?.error?.message === 'string' ? reply.error.message.trim() : '';
            } catch (parseError) {
                if (!(parseError instanceof SyntaxError)) throw parseError;
            }
            const rejected = /^(?:(?:bad request|not found):\s*)?(?:no valid session id provided|server not initialized|(?:invalid|expired|unknown) session(?: id)?|session(?: id)? (?:not found|expired|invalid))\.?$/i.test(reason);
            if (!rejected && error.code !== 404) throw error;
            if (this.client === used) {
                const options = this.remote;
                this.renewal ??= (async () => {
                    const next = new BridgeClient(this.info);
                    try {
                        await next.connectWithHeaders(options);
                        this.client = next.client;
                    } catch (failure) {
                        await next.close().catch(() => {});
                        throw failure;
                    }
                    await used.close().catch(() => {});
                })().finally(() => { this.renewal = undefined; });
                if (!rejected) {
                    // The command socket is shared by every service. Report uncertainty immediately.
                    this.renewal.catch(() => {});
                    throw error;
                }
                try {
                    await this.renewal;
                } catch (failure) {
                    throw new SessionRenewalFailed(`Session expired; reconnect failed: ${String(failure)}`);
                }
            }
            // A generic gateway 404 warrants a fresh connection, but does not prove a write was rejected.
            if (rejected) throw new ExpiredToolSession(error.message);
            throw error;
        }
    }

    close(): Promise<void> {
        return this.client.close();
    }
}

let client: BridgeClient | null = null;
let serviceName: string;
let serviceInfo: McpServiceInfo;

/**
 * 展开路径中的 ~ 符号为用户主目录
 */
function expandPath(filePath: string): string {
    if (!filePath) return filePath;
    if (filePath.startsWith('~/') || filePath === '~') {
        return path.join(os.homedir(), filePath.slice(1));
    }
    return filePath;
}

const handlers = {
    async init(params: { serviceName: string, serviceInfo: McpServiceInfo }) {
        serviceName = params.serviceName;
        serviceInfo = params.serviceInfo;

        client = new BridgeClient({
            name: `helper-for-${serviceName}`,
            version: '1.0.0',
        });

        try {
            if (serviceInfo.type === 'local') {
                let workingDir = serviceInfo.cwd || path.join(os.homedir(), 'mcp_plugins', serviceName);
                workingDir = expandPath(workingDir);

                let actualCommand = expandPath(serviceInfo.command!);
                let actualArgs = serviceInfo.args || [];
                if (actualCommand === 'npx') {
                    actualCommand = 'pnpm';
                    const filteredArgs = actualArgs.filter((arg: string) => arg !== '-y' && arg !== '--yes');
                    actualArgs = ['dlx', ...filteredArgs];
                }

                const mergedEnv = {
                    ...process.env,
                    ...serviceInfo.env,
                    ...(serviceInfo.env?.npm_config_cache ? {} : { npm_config_cache: path.join(workingDir, '.npm-cache') }),
                    ...(serviceInfo.env?.npm_config_prefer_offline ? {} : { npm_config_prefer_offline: 'true' }),
                    ...(serviceInfo.env?.UV_LINK_MODE ? {} : { UV_LINK_MODE: 'copy' }),
                    ...(os.platform() === 'linux' ? { NODE_OPTIONS: '--openssl-legacy-provider' } : {}),
                };

                await client.connectStdio({
                    command: actualCommand,
                    args: actualArgs,
                    cwd: workingDir,
                    env: mergedEnv,
                });

            } else if (serviceInfo.type === 'remote') {
                // Build headers for authentication
                const headers: Record<string, string> = {};

                // Add bearer token if provided
                if (serviceInfo.bearerToken) {
                    headers['Authorization'] = `Bearer ${serviceInfo.bearerToken}`;
                }

                // Merge custom headers if provided
                if (serviceInfo.headers) {
                    Object.assign(headers, serviceInfo.headers);
                }

                // 使用扩展的 connectWithHeaders 方法传递 headers
                await client.connectWithHeaders({
                    url: serviceInfo.endpoint!,
                    headers: Object.keys(headers).length > 0 ? headers : undefined,
                    connectionType: serviceInfo.connectionType
                });
            }

            console.log(`[${serviceName}] Helper connected successfully.`);

            // Fetch tools and notify parent
            const tools = await client.getAllTools();
            process.send!({
                event: 'ready',
                params: { serviceName, tools }
            });

        } catch (error) {
            const errorMessage = error instanceof Error ? error.message : String(error);
            console.error(`[${serviceName}] Helper connection failed: ${errorMessage}`);
            process.send!({
                event: 'closed',
                params: { serviceName, error: errorMessage }
            });
            // Exit after sending error to allow parent to restart
            process.exit(1);
        }
    },

    async toolcall(params: { id: string, name: string, args: any }) {
        if (!client) {
            process.send!({
                event: 'tool_result',
                id: params.id,
                result: { success: false, error: { message: 'Client not initialized', delivery: 'not-sent' } }
            });
            return;
        }
        try {
            const result = await client.callTool({
                name: params.name,
                arguments: params.args || {},
            });

            const toolCallResult = { content: result.content };
            const firstContent = result.content[0];
            const toolCallError = result.isError
                ? {
                    code: -32000,
                    delivery: 'answered',
                    message: firstContent?.type === "text" ? firstContent.text : "Remote tool error",
                }
                : undefined;

            process.send!({
                event: 'tool_result',
                id: params.id,
                result: {
                    success: !toolCallError,
                    result: toolCallResult,
                    error: toolCallError
                }
            });

        } catch (error) {
            const errorMessage = error instanceof Error ? error.message : String(error);
            const delivery = error instanceof ToolNotSent ? 'not-sent' : error instanceof ExpiredToolSession ? 'session-rejected' : error instanceof SessionRenewalFailed ? 'answered' :
                (error instanceof McpError && [ErrorCode.InvalidParams, ErrorCode.MethodNotFound, ErrorCode.InvalidRequest].includes(error.code)) ||
                (error instanceof StreamableHTTPError && [401, 403, 405, 429].includes(error.code ?? -1))
                    ? 'answered' : 'unknown';
            process.send!({
                event: 'tool_result',
                id: params.id,
                result: {
                    success: false,
                    error: { message: `Tool call failed: ${errorMessage}`, delivery }
                }
            });
        }
    },

    async shutdown() {
        if (client) {
            await client.close();
        }
        process.exit(0);
    }
};

process.on('message', async (message: { command: string, id?: string, params: any }) => {
    const handler = handlers[message.command as keyof typeof handlers];
    if (handler) {
        if (message.command === 'toolcall') {
            await handler({ id: message.id!, ...message.params });
        } else {
            await (handler as (p: any) => Promise<void>)(message.params);
        }
    } else {
        console.error(`[${serviceName}] Helper received unknown command: ${message.command}`);
    }
});

// Handle process exit
process.on('disconnect', () => {
    console.log(`[${serviceName}] Parent process disconnected. Shutting down helper.`);
    handlers.shutdown();
});

// Prevent crashing the helper process on unhandled exceptions
process.on('uncaughtException', (err) => {
    console.error(`[${serviceName}] Uncaught exception in helper: ${err.stack}`);
    process.send!({
        event: 'closed',
        params: { serviceName, error: `Uncaught exception: ${err.message}` }
    });
    process.exit(1);
});

process.on('unhandledRejection', (reason, promise) => {
    console.error(`[${serviceName}] Unhandled rejection in helper:`, reason);
    process.send!({
        event: 'closed',
        params: { serviceName, error: `Unhandled rejection: ${reason}` }
    });
    process.exit(1);
});

console.log('Spawn helper process started.');
