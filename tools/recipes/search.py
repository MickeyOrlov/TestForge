"""Local task lookup. Only recipe metadata and the query participate."""
import re

# Space-separated concepts must all occur, in any order. A trailing * matches
# word endings. Each recipe scores its best rule, so synonyms cannot stuff ranks.
TASKS = {
    "a11y": (
        "page* accessibility", "website accessibility", "axe", "wcag", "accessibility",
        "доступност* интерфейс*", "доступност* сайт*", "доступност* страниц*",
    ),
    "api-codegen": (
        "codegen", "client api", "client openapi", "generate client*", "клиент* api",
        "генерац* клиент*", "клиент* openapi", "генер* клиент*", "сгенер* клиент*",
    ),
    "api-discovery": (
        "endpoint*", "operation*", "catalog openapi", "list api", "эндпоинт*", "операци* openapi",
        "каталог api", "ручки api",
    ),
    "api-explorer": (
        "контракт* openapi", "контракт* swagger", "contract* openapi", "contract* swagger",
        "get openapi", "get swagger", "get операц*", "all get", "все get", "всех get",
        "ответ* json openapi", "json response openapi", "response openapi", "response swagger",
        "ответ* openapi", "ответ* swagger", "ответ* api", "response api",
    ),
    "api-fuzz": ("redact* url*", "mask* url*", "скры* url*", "замаскир* url*", "очист* url*", "маскир* url*"),
    "auth": (
        "авторизац* api", "api auth*", "http auth*", "авторизац* http", "auth", "authorization",
        "authentication", "login", "bearer", "jwt", "token*", "role*", "авторизац*", "аутентификац*",
        "логин*", "токен*", "ролей", "роль", "роли", "прав* доступ*",
    ),
    "contract": ("contract*", "контракт*", "json schema", "json схем*", "payload schema", "схем* сообщен*"),
    "contract-monitor": (
        "сравн* контракт*", "compare contract*", "drift", "compare message*", "message* shape*",
        "schema change*", "изменен* сообщен*", "сравн* сообщен*", "дрейф* контракт*",
    ),
    "data": ("fixture*", "template*", "test data", "фикстур*", "шаблон*", "тестов* данн*"),
    "db": ("database", "db", "postgres*", "sql", "csv", "h2", "бд", "баз* данн*", "постгрес*"),
    "db-contract": (
        "снимк* баз* данн*", "postgres* schema*", "database schema*", "db schema*",
        "database snapshot*", "db snapshot*", "снимк* бд", "схем* бд", "схем* баз* данн*",
        "схем* postgres*",
    ),
    "faults": ("toxiproxy", "fault*", "allowlist", "сбо*", "отказоустойчив*"),
    "flow": ("workflow*", "flow*", "transition*", "переход*", "цепочк* шаг*"),
    "gherkin": ("gherkin", "cucumber", "bdd", "геркин*"),
    "http": ("health*", "ping", "200", "http", "статус* http", "доступност* api", "доступност* сервис*"),
    "kafka": ("kafka* message*", "kafka* payload", "kafka* сообщен*", "kafka*", "кафк*"),
    "mail": ("mail", "mailpit", "email*", "smtp", "письм*", "почт*"),
    "mobile-appium": ("appium", "android", "ios", "mobile", "device*", "мобильн*", "устройств*"),
    "mock": ("wiremock", "mock*", "stub*", "мок", "моки", "заглушк*"),
    "quality": (
        "junit* report*", "отчет* junit*", "junit*", "quality gate", "test results",
        "результат* тест*", "качеств*",
    ),
    "rabbitmq": ("rabbit* message*", "rabbit* payload", "rabbit* сообщен*", "rabbit*", "amqp", "раббит*"),
    "reporting": ("report*", "summary", "отчет*", "сводк*"),
    "security": (
        "security", "headers", "безопасност*", "заголовк*", "заголов* безопасност*",
        "security headers",
    ),
    "security-audit": ("audit*", "аудит*", "аудит* безопасност*", "security audit*"),
    "state": ("state*", "tag*", "состояни*", "тег*"),
    "web": ("page*", "website", "prewarm", "страниц*", "сайт*", "прогре*"),
    "web-playwright": (
        "элемент* страниц*", "видим* элемент*", "кнопк* страниц*", "visible element*",
        "element* page*", "playwright page*", "браузер* страниц*", "playwright", "browser*",
        "chromium", "visible*", "element*", "ui", "браузер*", "элемент*", "видимост*", "кнопк*",
    ),
    "load": ("k6", "p95", "latency", "load", "performance", "нагруз*", "производительност*"),
}

# Broad hints break ties or provide candidates when the task is underspecified.
TOPICS = {
    "payload": ("contract",),
    "api": ("http", "api-discovery", "api-explorer"),
    "openapi": ("api-discovery", "api-explorer", "api-codegen"),
    "swagger": ("api-discovery", "api-explorer", "api-codegen"),
    "broker*": ("kafka", "rabbitmq"),
    "брокер*": ("kafka", "rabbitmq"),
    "очеред*": ("rabbitmq", "kafka"),
    "queue*": ("rabbitmq", "kafka"),
}


def words(text):
    return re.findall(r"[^\W_]+", text.casefold().replace("ё", "е"))


def find(cards, query, limit):
    if not 1 <= limit <= 10:
        raise ValueError("Expected --limit between 1 and 10")
    tokens = set(words(query))
    if not tokens:
        raise ValueError("Describe a task or supply a recipe ID")

    def matches(term):
        if term.endswith("*"):
            return any(token.startswith(term[:-1]) for token in tokens)
        return term in tokens

    exact = query.strip().casefold().removeprefix("module-")
    ranks = {}
    for topic, ids in TOPICS.items():
        if matches(topic):
            for weight, key in enumerate(reversed(ids), 1):
                ranks[key] = max(weight, ranks.get(key, 0))
    for key in cards:
        if key == exact:
            ranks = {key: 100}
            break
        rules = [rule.split() for rule in TASKS.get(key, ())]
        best = max((len(rule) for rule in rules if all(map(matches, rule))), default=0)
        if best:
            ranks[key] = 10 * best + ranks.get(key, 0)
    ranked = sorted(ranks, key=lambda key: (-ranks[key], key))
    results = []
    for key in ranked[:limit]:
        if results and ranks[ranked[0]] >= 10 and ranks[key] < 10:
            break
        card = cards[key]
        results.append(dict(id=key, goal=card["goal"], inputs=card["inputs"],
                            live="live" in card, next="show " + key))
    if not results:
        return dict(status="OK", matches=[], next="list")
    answer = dict(status="OK", matches=results)
    if ranked[0] == "api-explorer" and (matches("жив*") or matches("live") or matches("get")):
        answer["suggested"] = ["scenario", "api-explorer", "get"]
    if len(ranked) > 1 and (ranks[ranked[0]] < 10 or ranks[ranked[0]] // 10 == ranks[ranked[1]] // 10):
        answer["alternatives"] = [dict(id=k, goal=cards[k]["goal"]) for k in ranked[1:3]
                                  if ranks[k] // 10 == ranks[ranked[0]] // 10]
    return answer
