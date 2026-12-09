const assert = require('node:assert/strict');
const { fork } = require('node:child_process');
const { once } = require('node:events');
const { createServer } = require('node:http');
const { join } = require('node:path');
const test = require('node:test');

for (const [body, delivery, connections] of [
    ['Not Found', 'unknown', 2],
    ['<html>Not Found</html>', 'unknown', 2],
    ['null', 'unknown', 2],
    ['{"error":{"code":-32000,"message":"Session not found"}}', 'session-rejected', 2],
    ['{"error":{"code":-32601,"message":"Method not found"}}', 'answered', 1],
]) {
    test(`helper distinguishes ${body} on a sessionful write`, { timeout: 6000 }, async t => {
        let sessions = 0;
        let calls = 0;
        let finishRenewal;
        const release = new Promise(resolve => { finishRenewal = resolve; });
        const server = createServer(async (request, response) => {
            if (request.method !== 'POST') {
                response.writeHead(405).end();
                return;
            }
            const chunks = [];
            for await (const chunk of request) chunks.push(chunk);
            const rpc = JSON.parse(Buffer.concat(chunks).toString());
            if (rpc.method === 'tools/call' && rpc.params.name === 'write') {
                calls++;
                response.writeHead(404).end(body);
                return;
            }
            if (rpc.method === 'notifications/initialized') {
                response.writeHead(202).end();
                return;
            }
            const init = rpc.method === 'initialize';
            if (init) sessions++;
            if (init && sessions > 1 && delivery === 'unknown') await release;
            response.writeHead(200, {
                'content-type': 'application/json',
                'mcp-session-id': `session-${sessions}`,
            }).end(JSON.stringify({ jsonrpc: '2.0', id: rpc.id, result: init ? {
                protocolVersion: rpc.params.protocolVersion, serverInfo: { name: 'fixture', version: '1' }, capabilities: { tools: {} },
            } : rpc.method === 'tools/call' ? { content: [] } : { tools: [{ name: 'write', inputSchema: { type: 'object' } }] } }));
        });
        server.listen(0, '127.0.0.1');
        await once(server, 'listening');
        t.after(() => { finishRenewal(); server.closeAllConnections(); server.close(); });
        const child = fork(join(__dirname, '../../app/src/main/assets/bridge/spawn-helper.js'), [], { silent: true });
        t.after(() => child.kill());
        for (const [command, params, event] of [
            ['init', { serviceName: 'fixture', serviceInfo: { type: 'remote', endpoint: `http://127.0.0.1:${server.address().port}` } }, 'ready'],
            ['toolcall', { name: 'write', args: {} }, 'tool_result'],
        ]) {
            const reply = once(child, 'message');
            child.send({ command, params, id: 'request-1' });
            const [message] = await reply;
            assert.equal(message.event, event);
            if (event === 'tool_result') assert.equal(message.result.error.delivery, delivery);
        }
        finishRenewal();
        const reply = once(child, 'message');
        child.send({ command: 'toolcall', params: { name: 'probe', args: {} }, id: 'request-2' });
        assert.equal((await reply)[0].result.success, true);
        assert.equal(calls, 1);
        assert.equal(sessions, connections);
    });
}
