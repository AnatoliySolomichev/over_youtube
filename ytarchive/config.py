"""Загрузка конфига с раскрытием путей и валидацией."""

from __future__ import annotations

import tomllib
from dataclasses import dataclass, field
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parent.parent


@dataclass(frozen=True)
class TelegramConfig:
    bot_token: str
    channel_id: int
    owner_id: int = 0


@dataclass(frozen=True)
class HubConfig:
    listen_host: str = "127.0.0.1"
    listen_port: int = 8080
    token: str = ""
    choice_window_seconds: float = 90
    # Токен приложения на телефоне. Пусто — API ленты пускает по token.
    app_token: str = ""


@dataclass(frozen=True)
class FeedConfig:
    refresh_minutes: float = 15
    request_pause_seconds: float = 1.0


@dataclass(frozen=True)
class FeedCacheConfig:
    """Лента на ПК: непросмотренное качается заранее. Нужно только агенту."""

    enabled: bool = False
    dir: Path = Path.home() / "YouTube-лента"
    max_gb: float = 20
    profile: str = "360p"
    pause_seconds: float = 180
    max_hours: float = 4

    @property
    def max_bytes(self) -> int:
        return int(self.max_gb * 1024**3)


@dataclass(frozen=True)
class AgentConfig:
    hub_url: str = "http://127.0.0.1:8080"
    token: str = ""
    poll_seconds: float = 60
    # Раздача ленты на ПК телефону по домашней сети; 0 — выключена.
    lan_port: int = 8098
    lan_host: str = "0.0.0.0"


@dataclass(frozen=True)
class StorageConfig:
    buffer: Path
    archive: Path
    buffer_limit_gb: float = 15
    warn_at_percent: float = 70
    min_free_gb: float = 5
    clean_after_backup: bool = True

    @property
    def buffer_limit_bytes(self) -> int:
        return int(self.buffer_limit_gb * 1024**3)

    @property
    def min_free_bytes(self) -> int:
        return int(self.min_free_gb * 1024**3)


@dataclass(frozen=True)
class DownloadConfig:
    default_profile: str = "360p"
    subtitle_langs: tuple[str, ...] = ("ru", "en")
    allow_auto_subs: bool = True
    sleep_requests: float = 1.0
    retries: int = 5
    profiles: dict[str, str] = field(default_factory=dict)


@dataclass(frozen=True)
class ToolsConfig:
    deno: Path | None
    pot_provider_url: str = "http://127.0.0.1:4416"


@dataclass(frozen=True)
class TagsConfig:
    normalize: bool = True
    suggest_similar: bool = True
    similarity_threshold: float = 0.85


@dataclass(frozen=True)
class Config:
    role: str
    telegram: TelegramConfig
    hub: HubConfig
    agent: AgentConfig
    storage: StorageConfig
    download: DownloadConfig
    tools: ToolsConfig
    tags: TagsConfig
    path: Path
    feed: FeedConfig = field(default_factory=FeedConfig)
    feed_cache: FeedCacheConfig = field(default_factory=FeedCacheConfig)

    @property
    def db_path(self) -> Path:
        """У сервера база рядом с конфигом, у агента — в буфере, чтобы
        уезжать на внешний диск вместе с архивом."""
        if self.role == "hub":
            return PROJECT_ROOT / "data" / "hub.db"
        return self.storage.buffer / ".ytarchive" / "archive.db"


def _resolve(raw: str) -> Path:
    """Раскрывает ~ и делает относительные пути относительными корню проекта."""
    p = Path(raw).expanduser()
    return p if p.is_absolute() else (PROJECT_ROOT / p).resolve()


def load(path: Path | str | None = None) -> Config:
    path = Path(path) if path else PROJECT_ROOT / "config.toml"
    if not path.exists():
        raise FileNotFoundError(
            f"Нет {path}. Скопируй config.example.toml в config.toml и заполни."
        )

    with path.open("rb") as fh:
        raw = tomllib.load(fh)

    tg = raw.get("telegram", {})
    hb = raw.get("hub", {})
    ag = raw.get("agent", {})
    st = raw.get("storage", {})
    dl = raw.get("download", {})
    tl = raw.get("tools", {})
    tg_tags = raw.get("tags", {})
    fd = raw.get("feed", {})
    fc = raw.get("feed_cache", {})

    role = str(raw.get("role", "hub")).lower()
    if role not in {"hub", "agent"}:
        raise ValueError(f"role должен быть 'hub' или 'agent', а не {role!r}")

    profiles = dict(dl.get("profiles", {}))
    default_profile = dl.get("default_profile", "360p")
    if profiles and default_profile not in profiles:
        raise ValueError(
            f"default_profile={default_profile!r} нет среди профилей: "
            f"{', '.join(sorted(profiles))}"
        )

    deno_raw = tl.get("deno")
    deno = _resolve(deno_raw) if deno_raw else None

    return Config(
        role=role,
        telegram=TelegramConfig(
            bot_token=tg.get("bot_token", ""),
            channel_id=int(tg.get("channel_id", 0)),
            owner_id=int(tg.get("owner_id", 0)),
        ),
        hub=HubConfig(
            listen_host=hb.get("listen_host", "127.0.0.1"),
            listen_port=int(hb.get("listen_port", 8080)),
            token=hb.get("token", ""),
            choice_window_seconds=float(hb.get("choice_window_seconds", 90)),
            app_token=hb.get("app_token", ""),
        ),
        agent=AgentConfig(
            hub_url=ag.get("hub_url", "http://127.0.0.1:8080").rstrip("/"),
            token=ag.get("token", ""),
            poll_seconds=float(ag.get("poll_seconds", 60)),
            lan_port=int(ag.get("lan_port", 8098)),
            lan_host=str(ag.get("lan_host", "0.0.0.0")),
        ),
        storage=StorageConfig(
            buffer=_resolve(st.get("buffer", "~/YouTube-буфер")),
            archive=_resolve(st.get("archive", "/media/solo/YouTube-архив")),
            buffer_limit_gb=float(st.get("buffer_limit_gb", 15)),
            warn_at_percent=float(st.get("warn_at_percent", 70)),
            min_free_gb=float(st.get("min_free_gb", 5)),
            clean_after_backup=bool(st.get("clean_after_backup", True)),
        ),
        download=DownloadConfig(
            default_profile=default_profile,
            subtitle_langs=tuple(dl.get("subtitle_langs", ["ru", "en"])),
            allow_auto_subs=bool(dl.get("allow_auto_subs", True)),
            sleep_requests=float(dl.get("sleep_requests", 1.0)),
            retries=int(dl.get("retries", 5)),
            profiles=profiles,
        ),
        tools=ToolsConfig(
            deno=deno,
            pot_provider_url=tl.get("pot_provider_url", "http://127.0.0.1:4416"),
        ),
        tags=TagsConfig(
            normalize=bool(tg_tags.get("normalize", True)),
            suggest_similar=bool(tg_tags.get("suggest_similar", True)),
            similarity_threshold=float(tg_tags.get("similarity_threshold", 0.85)),
        ),
        path=path,
        feed=FeedConfig(
            refresh_minutes=float(fd.get("refresh_minutes", 15)),
            request_pause_seconds=float(fd.get("request_pause_seconds", 1.0)),
        ),
        feed_cache=_feed_cache(fc, profiles),
    )


def _feed_cache(fc: dict, profiles: dict) -> FeedCacheConfig:
    profile = fc.get("profile", "360p")
    if profiles and profile not in profiles:
        raise ValueError(
            f"[feed_cache].profile={profile!r} нет среди профилей: "
            f"{', '.join(sorted(profiles))}"
        )
    return FeedCacheConfig(
        enabled=bool(fc.get("enabled", False)),
        dir=_resolve(fc.get("dir", "~/YouTube-лента")),
        max_gb=float(fc.get("max_gb", 20)),
        profile=profile,
        pause_seconds=float(fc.get("pause_seconds", 180)),
        max_hours=float(fc.get("max_hours", 4)),
    )
