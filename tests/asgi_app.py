"""A minimal ASGI app for scripts/run-uvicorn-client-test.sh: served by REAL uvicorn so dsh-link's HTTP client
is exercised against the same server stack as dsh-api (protocol-level bugs, e.g. the JDK HttpClient's h2c
upgrade that uvicorn answers with 400, are invisible to the stdlib fake API). No dependency but uvicorn.

Any path, any method: requires `Authorization: Bearer tok` (else 401 {"error":"unauthorized"}), reads the whole
request body, and replies 200 {"method", "path", "body"} where body is the parsed JSON request body or null.
"""
import json


async def app(scope, receive, send):
    if scope["type"] != "http":
        return
    headers = {k.decode().lower(): v.decode() for k, v in scope["headers"]}
    body = b""
    while True:
        msg = await receive()
        body += msg.get("body", b"")
        if not msg.get("more_body"):
            break
    if headers.get("authorization") != "Bearer tok":
        status, out = 401, {"error": "unauthorized"}
    else:
        try:
            parsed = json.loads(body) if body else None
        except ValueError:
            parsed = "invalid-json"
        status, out = 200, {"method": scope["method"], "path": scope["path"], "body": parsed}
    data = json.dumps(out).encode()
    await send({"type": "http.response.start", "status": status,
                "headers": [(b"content-type", b"application/json"), (b"content-length", str(len(data)).encode())]})
    await send({"type": "http.response.body", "body": data})
