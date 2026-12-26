"""Расшифровка не теряется при сбое ИИ-обработки, а ошибки провайдеров видны и различимы."""

import asyncio
import json

import httpx
import pytest
import respx

from app.core.config import Settings
from app.providers.catalog import SBER_OAUTH_URL
from app.providers.llm import MockLLM
from tests.conftest import M4A, auth, register
from tests.test_user_keys import GIGA, SBER_KEY, ai, chat_ok, oauth_ok

WHISPER = "https://api.openai.com/v1/audio/transcriptions"
RAW = "сегодня разбираем индексы"
OPENAI_KEY = "sk-proj-" + "x" * 40
GIGA_CONFIG = json.dumps(ai("llm", provider="gigachat", api_key=SBER_KEY))


def process(client, tokens, **data):
    return client.post("/api/process", files={"file": ("a.m4a", M4A, "audio/mp4")}, data=data, headers=auth(tokens))


def whisper_client(make_client, **overrides):
    settings = {"stt_provider": "openai", "stt_api_key": "server-key", "provider_max_retries": 0} | overrides
    return make_client(**settings)


def test_providers_are_not_mocked_by_default(monkeypatch):
    for name in ("STT_PROVIDER", "LLM_PROVIDER"):
        monkeypatch.delenv(name, raising=False)
    s = Settings(_env_file=None)
    assert (s.stt_provider, s.llm_provider) == ("none", "none")


def test_gigachat_success_returns_raw_and_corrected(make_client):
    c = whisper_client(make_client)
    t = register(c)
    with respx.mock:
        respx.post(WHISPER).mock(return_value=httpx.Response(200, json={"text": RAW}))
        oauth = respx.post(SBER_OAUTH_URL).mock(return_value=oauth_ok())
        respx.post(f"{GIGA}/chat/completions").mock(return_value=chat_ok("Сегодня разбираем индексы."))
        r = process(c, t, ai_config=GIGA_CONFIG)
    assert r.json() == {"raw_text": RAW, "corrected_text": "Сегодня разбираем индексы."}
    assert oauth.calls[0].request.headers["authorization"] == f"Basic {SBER_KEY}"


@pytest.mark.parametrize(
    ("oauth", "chat", "expected"),
    [
        (httpx.Response(401), chat_ok("x"), "Ключ не подошёл"),
        (httpx.Response(400), chat_ok("x"), "не принял ключ"),
        (oauth_ok(), httpx.Response(503), "временно недоступен"),
        (oauth_ok(), httpx.ConnectError("down"), "временно недоступен"),
        (oauth_ok(), chat_ok("   "), "пустой ответ"),
        (oauth_ok(), httpx.Response(200, text="<html>"), "временно недоступен"),
    ],
)
def test_gigachat_failure_keeps_transcript(make_client, oauth, chat, expected):
    c = whisper_client(make_client)
    t = register(c)
    with respx.mock(assert_all_called=False) as router:
        router.post(WHISPER).mock(return_value=httpx.Response(200, json={"text": RAW}))
        router.post(SBER_OAUTH_URL).mock(return_value=oauth)
        route = router.post(f"{GIGA}/chat/completions")
        if isinstance(chat, Exception):
            route.mock(side_effect=chat)
        else:
            route.mock(return_value=chat)
        r = process(c, t, ai_config=GIGA_CONFIG)
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["raw_text"] == body["corrected_text"] == RAW
    assert "GigaChat" in body["correction_error"] and expected in body["correction_error"]


def test_hung_correction_is_cut_off_and_keeps_transcript(make_client, monkeypatch):
    async def hang(*_args, **_kwargs):
        await asyncio.sleep(30)

    monkeypatch.setattr(MockLLM, "correct", hang)
    c = make_client(llm_budget_s=0.2)
    t = register(c)
    r = process(c, t)
    assert r.status_code == 200, r.text
    assert r.json()["corrected_text"] == r.json()["raw_text"]
    assert "не ответил вовремя" in r.json()["correction_error"]


def test_missing_llm_key_keeps_transcript(make_client):
    c = make_client(llm_provider="none")
    t = register(c)
    r = process(c, t)
    assert r.status_code == 200, r.text
    assert r.json()["raw_text"] and "не настроена нейросеть" in r.json()["correction_error"]


def test_exhausted_correction_quota_keeps_transcript(make_client):
    c = make_client(daily_correct_chars=1)
    t = register(c)
    r = process(c, t)
    assert r.status_code == 200, r.text
    assert "лимит" in r.json()["correction_error"]


def test_missing_stt_key_is_an_explicit_error(make_client):
    c = make_client(stt_provider="none")
    t = register(c)
    r = process(c, t)
    assert r.status_code == 400
    assert "распознавания речи" in r.json()["detail"]


@pytest.mark.parametrize(("provider_status", "expected"), [(401, 424), (402, 424), (503, 502)])
def test_stt_error_status_tells_whether_retry_helps(make_client, provider_status, expected):
    c = whisper_client(make_client)
    t = register(c)
    cfg = json.dumps(ai("stt", provider="openai", api_key=OPENAI_KEY))
    with respx.mock:
        respx.post(WHISPER).mock(return_value=httpx.Response(provider_status))
        r = process(c, t, ai_config=cfg)
    assert r.status_code == expected
    assert r.json()["detail"].startswith("Whisper (OpenAI):")


@pytest.mark.parametrize(("oauth_status", "message"), [(401, "Ключ не подошёл"), (400, "не принял ключ авторизации")])
def test_check_rejects_wrong_gigachat_key(client, oauth_status, message):
    t = register(client)
    with respx.mock:
        respx.post(SBER_OAUTH_URL).mock(return_value=httpx.Response(oauth_status, text="internal"))
        r = client.post(
            "/api/ai/check",
            json={"kind": "llm", "credentials": {"provider": "gigachat", "api_key": SBER_KEY}},
            headers=auth(t),
        )
    assert r.json()["ok"] is False and message in r.json()["message"]
    assert SBER_KEY not in r.text


@pytest.mark.parametrize("key", ["ключ-из-русских-букв", "abcdefgh\nX-Injected: 1", "abcd efgh ijkl"])
def test_key_with_forbidden_characters_is_rejected_without_echo(client, key):
    t = register(client)
    r = client.post(
        "/api/ai/check",
        json={"kind": "llm", "credentials": {"provider": "gigachat", "api_key": key}},
        headers=auth(t),
    )
    assert r.json()["ok"] is False and "недопустимые символы" in r.json()["message"]
    assert key not in r.text


def test_key_pasted_with_surrounding_whitespace_works(client):
    t = register(client)
    with respx.mock:
        oauth = respx.post(SBER_OAUTH_URL).mock(return_value=oauth_ok())
        r = client.post(
            "/api/ai/check",
            json={"kind": "llm", "credentials": {"provider": "gigachat", "api_key": f"  {SBER_KEY}\n"}},
            headers=auth(t),
        )
    assert r.json()["ok"] is True
    assert oauth.calls[0].request.headers["authorization"] == f"Basic {SBER_KEY}"


def test_rejected_server_key_is_named_instead_of_promising_a_retry(make_client):
    """Ключ сервера отклонён: «попробуйте позже» было бы неправдой."""
    c = whisper_client(make_client, llm_provider="gigachat", llm_api_key=SBER_KEY)
    t = register(c)
    with respx.mock:
        respx.post(WHISPER).mock(return_value=httpx.Response(200, json={"text": RAW}))
        respx.post(SBER_OAUTH_URL).mock(return_value=httpx.Response(401, text="clientId is absent in db"))
        r = process(c, t)
        assert r.json()["raw_text"] == RAW
        assert "Ключ сервера отклонён" in r.json()["correction_error"]
        assert "позже" not in r.json()["correction_error"] and "clientId" not in r.text

        respx.post(WHISPER).mock(return_value=httpx.Response(401))
        r = process(c, t)
    assert r.status_code == 424
    assert "Ключ сервера отклонён" in r.json()["detail"]
