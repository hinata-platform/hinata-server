#!/usr/bin/env python3
"""Live check of sign-in with Apple and Google (HP-24) against a local stack.

Starts its own MongoDB, Mailpit and an OpenID mock provider in Docker, runs Hinata Connect
(hinata-gateway) and this server from source with throwaway keys made in memory, enrols the
server at Connect the way an operator does, and walks every case end to end over HTTP:

  new account (approval off), waiting account (approval on), signing in again natively,
  an invitation, an address that belongs to an account, cancelling, linking from inside an
  account and removing the link, two-factor, no mail to Apple's relay without a registered
  sender, and deleting an account with Apple's grants revoked (counted at the stand-in for
  Apple's token endpoint).

Nothing is written to disk but the process logs (no keys in them) under --logs. Only the
Python standard library, Docker, Java and openssl are needed.

    python3 tools/social-live/social_live.py [--keep] [--logs DIR]
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import hmac
import http.client
import http.server
import json
import os
import re
import secrets
import shutil
import signal
import socket
import struct
import subprocess
import sys
import threading
import time
import urllib.parse
from dataclasses import dataclass, field
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
SERVER_DIR = ROOT / "hinata-server"
GATEWAY_DIR = ROOT / "hinata-gateway"

PREFIX = "social-live"
MONGO_PORT, SMTP_PORT, MAILPIT_PORT = 27117, 11125, 18125
MOCK_PORT, APPLE_PROXY_PORT = 18190, 18191
GATEWAY_PORT, SERVER_PORT = 18180, 18181
GATEWAY = f"http://localhost:{GATEWAY_PORT}"
SERVER = f"http://localhost:{SERVER_PORT}"
MOCK = f"http://localhost:{MOCK_PORT}"
MAILPIT = f"http://localhost:{MAILPIT_PORT}"
WEB_ORIGIN = "http://localhost:15199"

SERVICES_ID = "com.example.signin"
BUNDLE_ID = "com.ahmadre.hinata"
GOOGLE_CLIENT = "web-client.local"
DEVICE_REDIRECT = "https://device.invalid/cb"
SENDER = "hinata@live.test"  # not registered for Apple's relay: GATEWAY_SOCIAL_RELAY_SENDER_DOMAINS
APPLE_RELAY_EMAIL = "x7k2live@privaterelay.appleid.com"

# The one Apple identity of the run: the mock answers every Apple token request with it.
MOCK_CONFIG = {
    "interactiveLogin": False,
    "tokenCallbacks": [{
        "issuerId": "apple",
        "tokenExpiry": 300,
        "requestMappings": [{
            "requestParam": "grant_type",
            "match": "*",
            "claims": {
                "sub": "001234.live.apple",
                "aud": ["${clientId}"],
                "email": APPLE_RELAY_EMAIL,
                "email_verified": "true",
                "is_private_email": "true",
            },
        }],
    }],
}


# --------------------------------------------------------------------------- output


class Check:
    def __init__(self) -> None:
        self.passed: list[str] = []
        self.failed: list[str] = []

    def that(self, ok: bool, what: str, detail: str = "") -> bool:
        line = f"{'OK  ' if ok else 'FAIL'} {what}" + (f"  ({detail})" if detail and not ok else "")
        print(line, flush=True)
        (self.passed if ok else self.failed).append(what)
        return ok


CHECK = Check()


def section(title: str) -> None:
    print(f"\n== {title}", flush=True)


# --------------------------------------------------------------------------- HTTP


@dataclass
class Response:
    status: int
    headers: dict[str, list[str]]
    body: bytes

    def header(self, name: str) -> str | None:
        values = self.headers.get(name.lower())
        return values[0] if values else None

    def json(self):
        return json.loads(self.body or b"null")

    @property
    def text(self) -> str:
        return self.body.decode("utf-8", "replace")

    @property
    def location(self) -> str:
        return self.header("location") or ""


def call(method: str, url: str, *, body=None, form=None, headers=None, bearer=None, cookie=None) -> Response:
    """One request, redirects not followed."""
    parts = urllib.parse.urlsplit(url)
    conn = http.client.HTTPConnection(parts.hostname, parts.port, timeout=30)
    path = parts.path + (f"?{parts.query}" if parts.query else "")
    sent = dict(headers or {})
    sent.setdefault("Accept-Language", "en")
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        sent["Content-Type"] = "application/json"
    elif form is not None:
        data = urllib.parse.urlencode(form).encode()
        sent["Content-Type"] = "application/x-www-form-urlencoded"
    if bearer:
        sent["Authorization"] = f"Bearer {bearer}"
    if cookie:
        sent["Cookie"] = cookie
    conn.request(method, path, body=data, headers=sent)
    raw = conn.getresponse()
    collected: dict[str, list[str]] = {}
    for name, value in raw.getheaders():
        collected.setdefault(name.lower(), []).append(value)
    response = Response(raw.status, collected, raw.read())
    conn.close()
    return response


def query(url: str) -> dict[str, str]:
    return {k: v[0] for k, v in urllib.parse.parse_qs(urllib.parse.urlsplit(url).query).items()}


def b64url(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode()


def wait_for(url: str, what: str, seconds: int, process: subprocess.Popen | None = None) -> None:
    deadline = time.time() + seconds
    while time.time() < deadline:
        if process is not None and process.poll() is not None:
            raise SystemExit(f"{what} stopped while starting (exit {process.returncode}); see its log")
        try:
            if call("GET", url).status < 500:
                return
        except OSError:
            pass
        time.sleep(2)
    raise SystemExit(f"{what} did not come up within {seconds}s")


# --------------------------------------------------------------------------- stack


@dataclass
class Stack:
    logs: Path
    keep: bool
    processes: list[subprocess.Popen] = field(default_factory=list)
    containers: list[str] = field(default_factory=list)
    proxy: http.server.ThreadingHTTPServer | None = None
    web: http.server.ThreadingHTTPServer | None = None

    def docker(self, name: str, *args: str) -> None:
        full = f"{PREFIX}-{name}"
        subprocess.run(["docker", "rm", "-f", full], capture_output=True)
        subprocess.run(["docker", "run", "-d", "--name", full, *args], check=True, capture_output=True)
        self.containers.append(full)

    def start_java(self, name: str, cwd: Path, env: dict[str, str]) -> subprocess.Popen:
        """Builds the project's jar and runs it with a small heap: two JVMs beside Docker."""
        log = open(self.logs / f"{name}.log", "w")
        subprocess.run(["./gradlew", "--no-daemon", "-q", "bootJar", "-Dorg.gradle.jvmargs=-Xmx1g"], cwd=cwd,
                       check=True, stdout=log, stderr=subprocess.STDOUT)
        jar = max((p for p in (cwd / "build" / "libs").glob("*.jar") if not p.name.endswith("-plain.jar")),
                  key=lambda p: p.stat().st_mtime)
        full_env = {k: v for k, v in os.environ.items() if not k.startswith(("HINATA_", "GATEWAY_", "SPRING_"))}
        full_env.update(env)
        process = subprocess.Popen(["java", "-Xmx768m", f"-Djdk.net.hosts.file={self.hosts_file()}",
                                    "-jar", str(jar)], cwd=cwd, env=full_env,
                                   stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
        self.processes.append(process)
        return process

    def hosts_file(self) -> Path:
        """Names for the JVMs to resolve without asking the network: everything here is local.

        On a Mac the reverse lookup of the machine's own name can take 30 s, and JavaMail asks it
        for the greeting of every mail; with this file it is answered at once.
        """
        path = self.logs / "hosts"
        if not path.exists():
            name = socket.gethostname()
            path.write_text(f"127.0.0.1 localhost {name} {name.split('.')[0]}\n::1 localhost\n")
        return path

    @staticmethod
    def signal(process: subprocess.Popen, sig: int) -> None:
        """Signals the JVM's process group, or the JVM alone where the group cannot be reached."""
        try:
            os.killpg(process.pid, sig)
        except (ProcessLookupError, PermissionError):
            try:
                process.send_signal(sig)
            except ProcessLookupError:
                pass

    def down(self) -> None:
        if self.keep:
            print("\n--keep: stack left running (stop with docker rm -f and the two java processes)")
            return
        for process in self.processes:
            if process.poll() is None:
                self.signal(process, signal.SIGTERM)
        for process in self.processes:
            try:
                process.wait(timeout=60)
            except subprocess.TimeoutExpired:
                self.signal(process, signal.SIGKILL)
                process.wait(timeout=10)
        for name in self.containers:
            subprocess.run(["docker", "rm", "-f", name], capture_output=True)
        if self.proxy:
            self.proxy.shutdown()
        if self.web:
            self.web.shutdown()


REVOKES: list[str] = []


class WebOrigin(http.server.BaseHTTPRequestHandler):
    """The web app's origin, as far as Connect looks at it: the domain challenge, as the
    instance's web host would serve it by passing it on from the server."""

    def do_GET(self) -> None:  # noqa: N802
        answer = call("GET", f"{SERVER}{self.path}") if self.path == "/.well-known/hinata-connect-challenge" \
            else None
        status = answer.status if answer else 404
        body = answer.body if answer else b""
        self.send_response(status)
        self.send_header("Content-Type", "text/plain")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args) -> None:
        pass


class AppleProxy(http.server.BaseHTTPRequestHandler):
    """Apple's token and revoke endpoints in front of the mock.

    Apple takes a code from the device without a redirect URI; the mock insists on the one the
    code was issued for, so it is added where the gateway (correctly) sends none. Revokes are
    counted before they are passed on.
    """

    def do_POST(self) -> None:  # noqa: N802
        form = self.rfile.read(int(self.headers.get("Content-Length", 0))).decode()
        if self.path.startswith("/revoke"):
            REVOKES.append(dict(urllib.parse.parse_qsl(form)).get("client_id", ""))
            target = f"{MOCK}/apple/revoke"
        else:
            if "redirect_uri=" not in form:
                form += "&redirect_uri=" + urllib.parse.quote(DEVICE_REDIRECT, safe="")
            target = f"{MOCK}/apple/token"
        answer = call("POST", target, headers={"Content-Type": "application/x-www-form-urlencoded"},
                      form=dict(urllib.parse.parse_qsl(form)))
        self.send_response(answer.status)
        self.send_header("Content-Type", answer.header("content-type") or "application/json")
        self.send_header("Content-Length", str(len(answer.body)))
        self.end_headers()
        self.wfile.write(answer.body)

    def log_message(self, *args) -> None:
        pass


def apple_private_key() -> str:
    """A throwaway P-256 key, PKCS#8 PEM, kept in memory only."""
    return subprocess.run(["openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:P-256"],
                          check=True, capture_output=True, text=True).stdout


def secret(size: int) -> str:
    return base64.b64encode(os.urandom(size)).decode()


def up(stack: Stack, admin_password: str) -> None:
    section("Stack")
    stack.docker("mongo", "-p", f"127.0.0.1:{MONGO_PORT}:27017", "mongo:8.2.12", "mongod", "--bind_ip_all")
    stack.docker("mailpit", "-p", f"127.0.0.1:{SMTP_PORT}:1025", "-p", f"127.0.0.1:{MAILPIT_PORT}:8025",
                 "axllent/mailpit:v1.34.1")
    stack.docker("mock", "-p", f"127.0.0.1:{MOCK_PORT}:8080", "-e", "SERVER_PORT=8080",
                 "-e", "JSON_CONFIG=" + json.dumps(MOCK_CONFIG), "ghcr.io/navikt/mock-oauth2-server:8.1.0")
    stack.proxy = http.server.ThreadingHTTPServer(("127.0.0.1", APPLE_PROXY_PORT), AppleProxy)
    threading.Thread(target=stack.proxy.serve_forever, daemon=True).start()
    web_port = urllib.parse.urlsplit(WEB_ORIGIN).port
    stack.web = http.server.ThreadingHTTPServer(("127.0.0.1", web_port), WebOrigin)
    threading.Thread(target=stack.web.serve_forever, daemon=True).start()
    wait_for(f"{MOCK}/apple/.well-known/openid-configuration", "mock provider", 90)
    wait_for(f"{MAILPIT}/api/v1/messages", "Mailpit", 60)

    proxy = f"http://localhost:{APPLE_PROXY_PORT}"
    gateway = stack.start_java("gateway", GATEWAY_DIR, {
        "SERVER_PORT": str(GATEWAY_PORT),
        "GATEWAY_STORE": "memory",
        # The gateway keeps instances and flows in MongoDB whatever its token store.
        "GATEWAY_MONGODB_URI": f"mongodb://localhost:{MONGO_PORT}/hinata_social_live_gateway",
        "GATEWAY_PORTAL_JWT_SECRET": secret(32),
        "GATEWAY_SECRET_ENCRYPTION_KEY": secret(32),
        "GATEWAY_PORTAL_REQUIRE_EMAIL_VERIFICATION": "false",
        "GATEWAY_EMAIL_ENABLED": "false",
        "GATEWAY_VERIFICATION_ENABLED": "true",
        "GATEWAY_VERIFICATION_ALLOW_PRIVATE": "true",
        "GATEWAY_SOCIAL_PUBLIC_BASE_URL": GATEWAY,
        "GATEWAY_SOCIAL_SEALING_KEY": secret(32),
        "GATEWAY_SOCIAL_RELAY_SENDER_DOMAINS": "relay-ok.test",
        "GATEWAY_SOCIAL_APPLE_TEAM_ID": "TEAM123456",
        "GATEWAY_SOCIAL_APPLE_KEY_ID": "KEY1234567",
        "GATEWAY_SOCIAL_APPLE_PRIVATE_KEY": apple_private_key(),
        "GATEWAY_SOCIAL_APPLE_SERVICES_ID": SERVICES_ID,
        "GATEWAY_SOCIAL_APPLE_BUNDLE_IDS": BUNDLE_ID,
        "GATEWAY_SOCIAL_APPLE_SCOPE": "openid name email",
        "GATEWAY_SOCIAL_APPLE_ISSUER": f"{MOCK}/apple",
        "GATEWAY_SOCIAL_APPLE_AUTHORIZE_URI": f"{MOCK}/apple/authorize",
        "GATEWAY_SOCIAL_APPLE_TOKEN_URI": f"{proxy}/token",
        "GATEWAY_SOCIAL_APPLE_REVOKE_URI": f"{proxy}/revoke",
        "GATEWAY_SOCIAL_APPLE_JWKS_URI": f"{MOCK}/apple/jwks",
        "GATEWAY_SOCIAL_GOOGLE_WEB_CLIENT_ID": GOOGLE_CLIENT,
        "GATEWAY_SOCIAL_GOOGLE_CLIENT_SECRET": secret(16),
        "GATEWAY_SOCIAL_GOOGLE_ISSUERS": f"{MOCK}/google",
        "GATEWAY_SOCIAL_GOOGLE_AUTHORIZE_URI": f"{MOCK}/google/authorize",
        "GATEWAY_SOCIAL_GOOGLE_TOKEN_URI": f"{MOCK}/google/token",
        "GATEWAY_SOCIAL_GOOGLE_JWKS_URI": f"{MOCK}/google/jwks",
    })
    server = stack.start_java("server", SERVER_DIR, {
        "HINATA_PORT": str(SERVER_PORT),
        "HINATA_MONGODB_URI": f"mongodb://localhost:{MONGO_PORT}/hinata_social_live",
        "HINATA_MONGO_TLS_ENABLED": "false",
        "HINATA_BASE_URL": SERVER,
        "HINATA_WEB_BASE_URL": WEB_ORIGIN,
        "HINATA_CORS_ALLOWED_ORIGINS": WEB_ORIGIN,
        "HINATA_GATEWAY_BASE_URL": GATEWAY,
        "HINATA_JWT_SECRET": secret(64),
        "HINATA_DATA_SECRET": secret(32),
        "HINATA_ICS_SECRET": secret(32),
        "HINATA_RATE_LIMIT_ENABLED": "false",
        "HINATA_SMTP_HOST": "127.0.0.1",  # Mailpit listens on IPv4 only
        "HINATA_SMTP_PORT": str(SMTP_PORT),
        "HINATA_SMTP_AUTH": "false",
        "HINATA_SMTP_STARTTLS": "false",
        "HINATA_MAIL_FROM": SENDER,
        "HINATA_SETUP_AUTO_COMPLETE": "true",
        "HINATA_SETUP_ORGANIZATION_NAME": "Social Live",
        "HINATA_SETUP_ADMIN_EMAIL": "admin@live.test",
        "HINATA_SETUP_ADMIN_USERNAME": "admin",
        "HINATA_SETUP_ADMIN_DISPLAY_NAME": "Admin",
        "HINATA_SETUP_ADMIN_PASSWORD": admin_password,
        "HINATA_S3_ACCESS_KEY": "unused",
        "HINATA_S3_SECRET_KEY": "unused-unused-unused",
    })
    wait_for(f"{GATEWAY}/health", "gateway", 300, gateway)
    wait_for(f"{SERVER}/api/v1/setup/status", "server", 400, server)
    print("stack up", flush=True)


# --------------------------------------------------------------------------- flows


def admin_token(password: str) -> str:
    # The setup that makes the administrator finishes just after the server reports ready.
    deadline = time.time() + 30
    while True:
        r = call("POST", f"{SERVER}/api/v1/auth/login", body={"identifier": "admin", "password": password})
        if r.status == 200 or time.time() > deadline:
            break
        time.sleep(1)
    if r.status != 200:
        raise SystemExit(f"admin login failed: {r.status} {r.text[:200]}")
    return r.json()["accessToken"]


def enrol(admin: str) -> None:
    section("Enrolment at Connect")
    operator = call("POST", f"{GATEWAY}/portal/auth/register",
                    body={"email": "operator@live.test", "password": secrets.token_urlsafe(18), "orgName": "Live"})
    session = operator.json()["token"]
    created = call("POST", f"{GATEWAY}/portal/instances", bearer=session,
                   body={"apiBaseUrl": SERVER, "webBaseUrl": WEB_ORIGIN}).json()
    instance_id = created["instance"]["id"]
    enrolled = call("POST", f"{SERVER}/api/v1/admin/connect/enroll", bearer=admin,
                    body={"token": created["enrollmentToken"]})
    CHECK.that(enrolled.status == 200, "server enrols with the operator's token", f"{enrolled.status}")
    verified = call("POST", f"{GATEWAY}/portal/instances/{instance_id}/verify", bearer=session).json()
    CHECK.that(verified.get("domainVerified") is True, "Connect verifies the server's domain", json.dumps(verified))
    status = call("GET", f"{SERVER}/api/v1/admin/connect", bearer=admin)
    CHECK.that(status.status == 200 and status.json().get("domainVerified") is True,
               "the server sees its domain verified", status.text[:200])


def settings(admin: str, **app) -> Response:
    current = call("GET", f"{SERVER}/api/v1/admin/settings", bearer=admin).json()
    current["app"].update(app)
    if app.get("requireAdminApproval") is False:
        # Letting new accounts in without approval wants the administrator's explicit yes.
        current["openAccessConfirmed"] = True
    return call("PUT", f"{SERVER}/api/v1/admin/settings", bearer=admin, body=current)


@dataclass
class Back:
    """Where the server sent the browser at the end: the app's callback with code or error."""
    location: str
    verifier: str

    @property
    def params(self) -> dict[str, str]:
        return query(self.location)


def gateway_page(start: Response) -> tuple[str, str]:
    """Follows the server's start to Connect's confirmation page: the flow id and its cookie."""
    page = call("GET", start.location)
    cookie_header = page.header("set-cookie") or ""
    match = re.search(r"(__Host-hns-([A-Za-z0-9_-]{43}))=([A-Za-z0-9_-]{43})", cookie_header)
    if page.status != 200 or not match:
        raise AssertionError(f"no confirmation page: {page.status}")
    return match.group(2), f"{match.group(1)}={match.group(3)}"


def browser(provider: str, *, invite: str | None = None, link: bool = False, cancel: bool = False,
            google: dict | None = None, google_sub: str = "") -> Back:
    """A whole browser sign-in, as the app's web view would walk it."""
    verifier = b64url(os.urandom(32))
    challenge = b64url(hashlib.sha256(verifier.encode()).digest())
    params = {"challenge": challenge}
    if invite:
        params["invite"] = invite
    if link:
        params["link"] = "1"
    start = call("GET", f"{SERVER}/api/v1/auth/social/{provider}/start?" + urllib.parse.urlencode(params))
    assert start.status == 302 and start.location.startswith(f"{GATEWAY}/social/{provider}/authorize"), start.status
    flow, cookie = gateway_page(start)
    if cancel:
        back = call("GET", f"{GATEWAY}/social/{provider}/cancel?f={flow}", cookie=cookie)
    else:
        to_provider = call("GET", f"{GATEWAY}/social/{provider}/continue?f={flow}", cookie=cookie)
        assert to_provider.status == 302, to_provider.status
        if provider == "apple":
            # Apple answers with an auto-submitting form (form_post).
            page = call("GET", to_provider.location)
            fields = dict(re.findall(r'name="(code|state)"\s+value="([^"]*)"', page.text))
            back = call("POST", f"{GATEWAY}/social/apple/callback", cookie=cookie, form={
                **fields, "user": json.dumps({"name": {"firstName": "Ada", "lastName": "Live"}})})
        else:
            # Google's account chooser: the person picks an account.
            login = call("POST", to_provider.location, form={"username": google_sub,
                                                             "claims": json.dumps(google or {})})
            assert login.status == 302, f"mock login {login.status}"
            callback = query(login.location)
            back = call("GET", f"{GATEWAY}/social/google/callback?" + urllib.parse.urlencode(callback),
                        cookie=cookie)
    assert back.status == 302 and back.location.startswith(f"{SERVER}/api/v1/auth/social/callback"), \
        f"connect answered {back.status}"
    final = call("GET", back.location)
    assert final.status == 302, f"server callback {final.status}"
    # RFC 9207: every way back names the server, so the app takes it only from where it started.
    assert query(final.location).get("iss") == SERVER, f"no iss: {final.location[:120]}"
    return Back(final.location, verifier)


def exchange(back: Back) -> dict:
    r = call("POST", f"{SERVER}/api/v1/auth/sso/exchange", body={"code": back.params["code"],
                                                                 "verifier": back.verifier})
    assert r.status == 200, f"exchange {r.status} {r.text[:200]}"
    return r.json()


def bound(nonce: str) -> str:
    """The nonce as the app hands it to Apple's sheet: bound to the server it talks to."""
    return b64url(hashlib.sha256(f"{nonce}|{SERVER}".encode()).digest())


def apple_device_tokens(nonce: str) -> tuple[str, str]:
    """What Sign in with Apple hands the app on the device: an ID token with the nonce, and a code."""
    def code() -> str:
        r = call("GET", f"{MOCK}/apple/authorize?" + urllib.parse.urlencode({
            "client_id": BUNDLE_ID, "response_type": "code", "scope": "openid", "state": "device",
            "nonce": nonce, "redirect_uri": DEVICE_REDIRECT}))
        assert r.status == 302, f"mock authorize {r.status}"
        return query(r.location)["code"]

    token = call("POST", f"{MOCK}/apple/token", form={
        "grant_type": "authorization_code", "code": code(), "client_id": BUNDLE_ID,
        "redirect_uri": DEVICE_REDIRECT}).json()
    return token["id_token"], code()


def apple_native(unbound: bool = False) -> Response:
    nonce = call("POST", f"{SERVER}/api/v1/auth/social/apple/nonce").json()["nonce"]
    id_token, code = apple_device_tokens(nonce if unbound else bound(nonce))
    return call("POST", f"{SERVER}/api/v1/auth/social/apple/native",
                body={"idToken": id_token, "authorizationCode": code, "nonce": nonce, "name": "Ada Live"})


def totp(secret_b32: str, at: float | None = None) -> str:
    key = base64.b32decode(secret_b32.upper() + "=" * (-len(secret_b32) % 8))
    counter = struct.pack(">Q", int((at or time.time()) // 30))
    digest = hmac.new(key, counter, hashlib.sha1).digest()
    offset = digest[-1] & 0x0F
    return f"{(struct.unpack('>I', digest[offset:offset + 4])[0] & 0x7FFFFFFF) % 1_000_000:06d}"


def mails_to(address: str) -> list[dict]:
    messages = call("GET", f"{MAILPIT}/api/v1/messages?limit=500").json().get("messages", [])
    return [m for m in messages if any(t.get("Address", "").lower() == address.lower() for t in m.get("To", []))]


def invite_token(address: str) -> str:
    """The invitation in the mail: a Connect relay link whose payload carries the token."""
    for _ in range(20):
        found = mails_to(address)
        if found:
            text = call("GET", f"{MAILPIT}/api/v1/message/{found[0]['ID']}").json().get("Text", "")
            link = re.search(rf"{re.escape(GATEWAY)}/l/([A-Za-z0-9_-]+)\.", text)
            if link:
                raw = link.group(1)
                payload = json.loads(base64.urlsafe_b64decode(raw + "=" * (-len(raw) % 4)))
                return payload["t"]
        time.sleep(1)
    raise AssertionError("no invitation mail")


# --------------------------------------------------------------------------- cases


def run_cases(admin_password: str) -> None:
    admin = admin_token(admin_password)
    enrol(admin)

    section("Switches")
    meta = call("GET", f"{SERVER}/api/v1/meta").json().get("socialSignIn", {})
    CHECK.that(meta.get("enabled") is False, "before the switch the app is offered nothing", json.dumps(meta))
    switched = settings(admin, socialAppleEnabled=True, socialGoogleEnabled=True, requireAdminApproval=False)
    CHECK.that(switched.status == 200, "Apple and Google switched on", f"{switched.status} {switched.text[:200]}")
    meta = call("GET", f"{SERVER}/api/v1/meta").json().get("socialSignIn", {})
    CHECK.that(meta.get("providers") == ["apple", "google"], "the app is offered Apple and Google", json.dumps(meta))

    section("New account with Apple (approval off)")
    back = browser("apple")
    tokens = exchange(back) if "code" in back.params else {}
    CHECK.that("accessToken" in tokens, "the browser path ends in a session", back.location[:80])
    me = call("GET", f"{SERVER}/api/v1/me", bearer=tokens.get("accessToken")).json() if tokens else {}
    apple_user = me.get("id")
    CHECK.that(me.get("email") == APPLE_RELAY_EMAIL, "the account has Apple's relay address")
    CHECK.that(me.get("displayName") == "Ada Live", "the name Apple sent is the display name", me.get("displayName"))

    section("Signing in again, natively")
    again = apple_native()
    CHECK.that(again.status == 200 and again.json().get("user", {}).get("id") == apple_user,
               "the app's own sheet finds the same account", f"{again.status} {again.text[:200]}")
    apple_access = again.json().get("accessToken") if again.status == 200 else None
    raw = apple_native(unbound=True)
    CHECK.that(raw.status == 400 and raw.json().get("details", {}).get("reason") == "nonce_mismatch",
               "a token for the bare nonce, not bound to this server, is refused", f"{raw.status} {raw.text[:200]}")

    section("Waiting account with Google (approval on)")
    settings(admin, requireAdminApproval=True)
    waiting = browser("google", google_sub="g-wait", google={"email": "wait@live.test", "email_verified": True,
                                                              "name": "Wanda Wait"})
    CHECK.that(waiting.params.get("error") == "pendingApproval", "a first sign-in waits for an administrator",
               waiting.location[:120])
    settings(admin, requireAdminApproval=False)

    section("An address that has an account already")
    taken = browser("google", google_sub="g-admin", google={"email": "admin@live.test", "email_verified": True})
    CHECK.that(taken.params.get("error") == "ssoAccountNotLinked", "the account is not taken over",
               taken.location[:120])

    section("Cancelling at Connect")
    cancelled = browser("google", cancel=True)
    CHECK.that(cancelled.params.get("error") == "cancelled", "a cancel comes back as cancelled",
               cancelled.location[:120])

    section("Invitation")
    invited = call("POST", f"{SERVER}/api/v1/admin/users/invite", bearer=admin,
                   body={"emails": ["invitee@live.test"], "admin": False})
    CHECK.that(invited.status == 202, "the administrator invites someone", f"{invited.status}")
    joined = browser("google", invite=invite_token("invitee@live.test"), google_sub="g-invitee",
                     google={"email": "someone.else@live.test", "email_verified": True, "name": "Ivy Invited"})
    joined_me = call("GET", f"{SERVER}/api/v1/me", bearer=exchange(joined)["accessToken"]).json() \
        if "code" in joined.params else {}
    CHECK.that(joined_me.get("email") == "invitee@live.test", "the invitation is completed with Google",
               joined.location[:120])

    section("Linking from inside an account, and removing the link")
    linking = browser("google", link=True, google_sub="g-admin", google={"email": "admin@live.test",
                                                                         "email_verified": True})
    CHECK.that(linking.params.get("link") == "1" and "code" in linking.params, "the link comes back as a link",
               linking.location[:120])
    without = call("POST", f"{SERVER}/api/v1/me/social/link/complete", bearer=admin,
                   body={"code": linking.params.get("code", "x"), "verifier": linking.verifier})
    CHECK.that(without.status == 400 and without.json().get("details", {}).get("code")
               == "error.social.confirmationRequired", "a link wants the password", f"{without.status}")
    linked = call("POST", f"{SERVER}/api/v1/me/social/link/complete", bearer=admin,
                  body={"code": linking.params.get("code", "x"), "verifier": linking.verifier,
                        "password": admin_password})
    CHECK.that(linked.status == 200 and [l["provider"] for l in linked.json().get("links", [])] == ["google"],
               "the password confirms the link", f"{linked.status} {linked.text[:200]}")
    via_google = browser("google", google_sub="g-admin", google={"email": "admin@live.test", "email_verified": True})
    admin_me = call("GET", f"{SERVER}/api/v1/me", bearer=exchange(via_google)["accessToken"]).json() \
        if "code" in via_google.params else {}
    CHECK.that(admin_me.get("username") == "admin", "Google now signs the administrator in",
               via_google.location[:120])
    removed = call("DELETE", f"{SERVER}/api/v1/me/social/google", bearer=admin)
    CHECK.that(removed.status == 200 and removed.json().get("links") == [], "the link is removed", f"{removed.status}")
    after = browser("google", google_sub="g-admin", google={"email": "admin@live.test", "email_verified": True})
    CHECK.that(after.params.get("error") == "ssoAccountNotLinked", "without the link Google no longer gets in",
               after.location[:120])

    section("Two-factor")
    setup = call("POST", f"{SERVER}/api/v1/me/2fa/totp/setup", bearer=apple_access).json()
    enabled = call("POST", f"{SERVER}/api/v1/me/2fa/totp/verify", bearer=apple_access,
                   body={"code": totp(setup["secret"])})
    CHECK.that(enabled.status == 200, "the Apple account turns on two-factor", f"{enabled.status}")
    recovery = enabled.json().get("recoveryCodes", []) if enabled.status == 200 else []
    early = call("POST", f"{SERVER}/api/v1/me/social/link/complete", bearer=apple_access,
                 body={"code": "x", "verifier": "y" * 43, "totpCode": recovery[0] if recovery else "000000"})
    CHECK.that(early.status == 409 and early.json().get("details", {}).get("code")
               == "error.social.confirmationUnavailable",
               "two-factor set up in this very session does not confirm a link", f"{early.status}")
    second = apple_native()
    body = second.json() if second.status == 200 else {}
    CHECK.that(body.get("mfaRequired") is True and not body.get("accessToken"),
               "a native sign-in then asks for the second step", second.text[:200])
    done = call("POST", f"{SERVER}/api/v1/auth/2fa", body={"mfaToken": body.get("mfaToken", "x"),
                                                           "code": totp(setup["secret"])})
    CHECK.that(done.status == 200 and done.json().get("accessToken"), "the code completes it", f"{done.status}")
    later = browser("google", link=True, google_sub="g-ada", google={"email": "ada.google@live.test",
                                                                     "email_verified": True})
    linked_later = call("POST", f"{SERVER}/api/v1/me/social/link/complete",
                        bearer=done.json().get("accessToken") if done.status == 200 else None,
                        body={"code": later.params.get("code", "x"), "verifier": later.verifier,
                              "totpCode": recovery[0] if recovery else "000000"})
    CHECK.that(linked_later.status == 200 and "google" in [l["provider"] for l in linked_later.json().get("links", [])],
               "in a later session a recovery code confirms the link", f"{linked_later.status} {linked_later.text[:200]}")

    section("Apple's relay")
    time.sleep(3)  # mail is sent asynchronously
    CHECK.that(len(mails_to("admin@live.test")) + len(mails_to("invitee@live.test")) > 0,
               "mail reaches ordinary addresses")
    CHECK.that(mails_to(APPLE_RELAY_EMAIL) == [], "no mail goes to the relay without a registered sender")

    section("Deleting the account revokes Apple")
    REVOKES.clear()
    deleted = call("DELETE", f"{SERVER}/api/v1/me", bearer=done.json().get("accessToken") if done.status == 200
                   else apple_access, body={"confirm": "DELETE"})
    CHECK.that(deleted.status == 204, "the person deletes their account", f"{deleted.status}")
    deadline = time.time() + 15  # Apple is let go of off the request
    while len(REVOKES) < 2 and time.time() < deadline:
        time.sleep(0.2)
    CHECK.that(sorted(REVOKES) == sorted([SERVICES_ID, BUNDLE_ID]),
               "both of Apple's grants are revoked, browser and app", f"{REVOKES}")
    gone = apple_native()
    CHECK.that(gone.status == 200 and gone.json().get("user", {}).get("id") != apple_user,
               "signing in with Apple again makes a new account", f"{gone.status}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--keep", action="store_true", help="leave the stack running")
    parser.add_argument("--logs", type=Path, default=Path(os.environ.get("TMPDIR", "/tmp")) / "social-live",
                        help="directory for the gateway and server logs")
    args = parser.parse_args()
    for tool in ("docker", "java", "openssl"):
        if not shutil.which(tool):
            raise SystemExit(f"{tool} is needed")
    args.logs.mkdir(parents=True, exist_ok=True)
    stack = Stack(args.logs, args.keep)
    admin_password = secrets.token_urlsafe(18)
    try:
        up(stack, admin_password)
        run_cases(admin_password)
    except AssertionError as error:
        CHECK.that(False, "the run went through", str(error))
    finally:
        stack.down()
    print(f"\n{len(CHECK.passed)} passed, {len(CHECK.failed)} failed")
    return 1 if CHECK.failed else 0


if __name__ == "__main__":
    sys.exit(main())
