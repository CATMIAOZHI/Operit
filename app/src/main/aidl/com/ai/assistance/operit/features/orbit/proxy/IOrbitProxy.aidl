package com.ai.assistance.operit.features.orbit.proxy;

// The proxy process's service, bound by the app. Every argument and answer is JSON.
interface IOrbitProxy {
    // Starts (or re-applies) the proxy with the given start parameters; answers {ok, error?, warnings?}.
    String start(String params);
    // One Concord JSON-RPC call; answers {ok, result?, error?}.
    String call(String method, String params, long timeoutMs);
    // {running, port, generation, error?}
    String status();
}
