"""Strict auto-escaped Jinja rendering and bounded EN/RU formatting for M6."""

from __future__ import annotations

import hashlib
import json
from collections.abc import Mapping
from datetime import UTC, datetime
from importlib.resources import files
from typing import Final, Self

from jinja2 import Environment, PackageLoader, StrictUndefined, select_autoescape
from markupsafe import Markup

SUPPORTED_LOCALES: Final = ("en", "ru")
STATIC_ASSET_DIGESTS: Final = {
    "archive-v1.css": "03a60e6a1518514d5f0580987db45de45430b35da73a6f7e5719e43aa615de56",
    "archive-v1.js": "453d4a7dcc2edac84a9e4803a585d680252365854623bcbf8278fd0d0ef1aab7",
    "game-mode-v1.css": "4b2fc0bace02050d4680d16fb5b8bac1547f6bc30404a49159cae534f7155e8a",
    "game-mode-v1.js": "a4b35fa69c328a46885609edf5570513954bffaf97ecba0b925350778896dd9c",
    "dispatch-status-v1.js": "8354a19c5be3b0a19e91bd2ca4c0c1fc3816ddddc2cdc75057ec3200963912dd",
    "admin-local-time-v1.js": "7d71fb9042df0b02d6566ff8381a4145aad696eae30ce4355a5f4215e6a71723",
    "vault-disk-v1.css": "8da59cf38522c55e64bc04b1a47c27845c1abaaac3c8e8a2e762214907cf5c0c",
    "vault-v1.js": "ffd036c58086c095206173342269a616a2911702ef4146ebbe294752c067b7f3",
    "vault-v1.css": "60447f7eb6401441d1144e1759774fc90512cc2350bce9219a92bd111775288f",
    "dashboard-health-v1.js": "cdb8a71622de2646f462e5102efed594a9dd517841ae359cda06252ab587739e",
    "diagnostics-v1.css": "124dbadc63d6fd92567c0cb2faf20097776497f295f3b4674a24767b4bed3abd",
    "pending-devices-v1.js": "4abff1406a26b159375f56ba653f0bd8990717917e08d5ed3417ad1ccd406739",
    "server-connection-v1.js": "49c106551e5f5cbafbbf070e21a28953d60606203b0bf0240e273b852cffd7f7",
    "qrcodegen-v1.js": "2511bc17f40a3c41d4a0578995db956b38997334d3d20113a5d4dc5c49c69480",
    "admin-forms-v1.js": "c6a81cd6dcad1625a67c183681b85bcf37e98326e74aa85aa16e6b44c3a96b97",
    "admin-v1.css": "b3c13018b1db8ec4c083b6f708ce473b1bf18aec620f73df81f7cbfc27d6b9ec",
    "users-v1.css": "d62640916910f57d5a3ddd706cbe46b18fbfc885f3d4af0f8d3960bea15f4475",
    "admin-v2.css": "bfa4fd0b0bf1b40fc0a270c84ea215966de0ec4330499bc6be3c9c835c156bf8",
    "passkeys-v1.js": "255da6abd9694ce4cd47bf7d63cc55a1a409f7ef3aa7c4245015711c037e05d7",
}
_MONTHS: Final = {
    "en": (
        "Jan",
        "Feb",
        "Mar",
        "Apr",
        "May",
        "Jun",
        "Jul",
        "Aug",
        "Sep",
        "Oct",
        "Nov",
        "Dec",
    ),
    "ru": (
        "янв.",
        "февр.",
        "мар.",
        "апр.",
        "мая",
        "июня",
        "июля",
        "авг.",
        "сент.",
        "окт.",
        "нояб.",
        "дек.",
    ),
}


class LocalTimeText(str):
    """UTC fallback text carrying its instant for browser-local presentation."""

    instant: datetime
    seconds: bool

    def __new__(cls, value: str, instant: datetime, *, seconds: bool = False) -> Self:
        result = super().__new__(cls, value)
        result.instant = instant
        result.seconds = seconds
        return result


def _finalize(value: object) -> object:
    if isinstance(value, LocalTimeText):
        tag = (
            '<time datetime="{}" data-local-time="seconds">{}</time>'
            if value.seconds
            else '<time datetime="{}" data-local-time>{}</time>'
        )
        return Markup(tag).format(value.instant.isoformat(), str(value))
    return value


class AdminTemplateRenderer:
    """Render only bundled templates with strict variables and HTML autoescaping."""

    def __init__(self) -> None:
        self._environment = Environment(
            loader=PackageLoader("autplay.web", "templates"),
            autoescape=select_autoescape(("html", "xml"), default=True),
            undefined=StrictUndefined,
            enable_async=False,
            auto_reload=False,
            finalize=_finalize,
        )
        self._catalogs = {locale: _load_catalog(locale) for locale in SUPPORTED_LOCALES}

    def render(
        self,
        template: str,
        *,
        locale: str,
        context: Mapping[str, object] | None = None,
    ) -> str:
        selected = locale if locale in SUPPORTED_LOCALES else "en"
        catalog = self._catalogs[selected]

        def translate(key: str) -> str:
            try:
                return catalog[key]
            except KeyError as error:
                raise ValueError("unknown admin translation key") from error

        values: dict[str, object] = {
            # Never render an unrecognized source or job error verbatim.
            "archive_label": lambda code: catalog.get(
                "mpw_code_" + str(code).lower().removeprefix("preservation."),
                catalog["mpw_unknown"],
            ),
            "locale": selected,
            "other_locale": "ru" if selected == "en" else "en",
            "t": translate,
            "format_datetime": lambda value, seconds=False: format_datetime(
                value, selected, seconds=seconds
            ),
            "local_time": lambda value: local_time(value, selected),
            "format_count": lambda value: format_count(value, selected),
            "format_bytes": lambda value: format_bytes(value, selected),
        }
        if context is not None:
            values.update(context)
        return self._environment.get_template(template).render(values)


def resolve_locale(explicit: str | None, accept_language: str | None) -> str:
    """Select only the two supported locales without persisting request headers."""

    if explicit in SUPPORTED_LOCALES:
        return explicit
    if accept_language:
        for item in accept_language.split(",")[:8]:
            language = item.split(";", 1)[0].strip().lower().split("-", 1)[0]
            if language in SUPPORTED_LOCALES:
                return language
    return "en"


def format_datetime(value: datetime | None, locale: str, *, seconds: bool = False) -> str:
    if value is None:
        return "—"
    normalized = value if value.tzinfo is not None else value.replace(tzinfo=UTC)
    normalized = normalized.astimezone(UTC)
    month = _MONTHS[locale][normalized.month - 1]
    clock = normalized.strftime("%H:%M:%S" if seconds else "%H:%M")
    if locale == "ru":
        text = f"{normalized.day} {month} {normalized.year}, {clock} UTC"
    else:
        text = f"{month} {normalized.day}, {normalized.year}, {clock} UTC"
    return LocalTimeText(text, normalized, seconds=seconds)


def local_time(value: datetime | str | None, locale: str) -> str:
    if isinstance(value, datetime) or value is None:
        return format_datetime(value, locale)
    if len(value) <= 64:
        try:
            return format_datetime(datetime.fromisoformat(value), locale)
        except ValueError:
            pass
    return "—"


def format_count(value: int, locale: str) -> str:
    separator = "\N{NO-BREAK SPACE}" if locale == "ru" else ","
    return f"{value:,}".replace(",", separator)


def format_bytes(value: int | None, locale: str) -> str:
    if value is None:
        return "—"
    units = ("B", "KiB", "MiB", "GiB", "TiB")
    amount = float(max(0, value))
    unit = units[0]
    for candidate in units:
        unit = candidate
        if amount < 1024 or candidate == units[-1]:
            break
        amount /= 1024
    rendered = f"{amount:.1f}" if unit != "B" else str(int(amount))
    if locale == "ru":
        rendered = rendered.replace(".", ",")
    return f"{rendered} {unit}"


def read_static_asset(name: str) -> tuple[bytes, str]:
    """Read one allowlisted bundled asset and verify its committed digest."""

    try:
        expected = STATIC_ASSET_DIGESTS[name]
    except KeyError as error:
        raise ValueError("unknown admin static asset") from error
    payload = files("autplay.web").joinpath("static", name).read_bytes()
    actual = hashlib.sha256(payload).hexdigest()
    if actual != expected:
        raise RuntimeError("admin static asset integrity check failed")
    return payload, expected


def _load_catalog(locale: str) -> dict[str, str]:
    resource = files("autplay.web").joinpath("i18n", f"{locale}.json")
    document = json.loads(resource.read_text(encoding="utf-8"))
    if not isinstance(document, dict) or not all(
        isinstance(key, str) and isinstance(value, str) for key, value in document.items()
    ):
        raise RuntimeError("invalid admin translation catalog")
    return dict(document)


__all__ = (
    "STATIC_ASSET_DIGESTS",
    "SUPPORTED_LOCALES",
    "AdminTemplateRenderer",
    "format_bytes",
    "format_count",
    "format_datetime",
    "read_static_asset",
    "resolve_locale",
)
