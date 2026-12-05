# Домен auth

## Назначение

Отвечает за аутентификацию, JWT, refresh tokens, локальный вход, SSO и управление методами входа пользователя.

## Публичный Facade

`AuthFacade`

- `me(AuthenticatedUser user)`
- `login(String email, String password, HttpServletRequest request, HttpServletResponse response)`
- `ssoLogin(String provider, String redirectPath, String authorization, String accept)`
- `ssoCallback(String provider, String code, String state, HttpServletRequest request, HttpServletResponse response)`
- `refresh(HttpServletRequest request, HttpServletResponse response)`
- `logout(HttpServletRequest request, HttpServletResponse response)`
- `updateProfile(AuthenticatedUser user, String email, String username, String timezone)`
- `changePassword(AuthenticatedUser user, String currentPassword, String newPassword)`
- `authMethods(AuthenticatedUser user)`
- `configureLocal(AuthenticatedUser user, String email, String password)`
- `deleteMethod(AuthenticatedUser user, String provider)`
- `createLocalIdentity(Integer userId, String passwordHash, LocalDateTime now)`
- `deleteIdentities(Integer userId)`
- `parseUserId(String token)`

## Публичные контракты

- `AuthMethodLocal`
- `AuthMethodProvider`
- `AuthMethods`
- `AuthTokens`
- `AuthUserProfile`

`POST /api/demo/save` возвращает 410 (`demo_session_unavailable`) при недоступной демосессии; вход в аккаунт сохраняется. Ошибки аккаунта и чужого владельца остаются 401, конфликт сохранённых ферм — 409. Формат ошибки `{detail}` не меняется; остальные demo API сохраняют прежние статусы.

## Владение данными

Домен владеет auth identity и refresh token таблицами. Профиль пользователя принадлежит домену `user`; auth получает и создает пользователя через публичный Facade домена `user`.

## Используемые домены

- `demo`
- `user`

## Внешние пользователи домена

- REST adapter `api`
- security filter в `common.config.security`
- домен `user`

## Алгоритм работы

Facade принимает сценарий входа, проверки, обновления или выхода. Engine
валидирует учетные данные, работает с identity и refresh token, выпускает
access token и управляет cookie. Профиль auth возвращает timezone и постоянный
признак онбординга из домена `user`. SSO flow строит redirect,
проверяет state, получает профиль провайдера и связывает identity с
пользователем.

Вход в связанный домашний кабинет использует одноразовый обмен через AuthFacade и проверку режима и владельца через AutomationFacade. Домен хранит связь исходного владельца с локальным профилем и ограниченный временем запрос. При связи с сайтом домашнее приложение получает часовой пояс владельца для расписаний. Автономный вход проверяет пароль локально. Внешние авторизации остаются на сайте.

SSO callback не передаёт access token через URL. После проверки провайдера он устанавливает защищённую refresh-cookie и перенаправляет только на разрешённый путь внутри `/app`; frontend восстанавливает access token отдельным refresh-запросом.

Демо использует отдельные JWT с token_use, id сессии и поколением, HttpOnly refresh-cookie и auth_demo_sessions. AuthFacade выдаёт, обновляет и отзывает их; DemoAccessPolicy разрешает обычные операции фермы, чтение плана, учёта воды и своих требований управления, ручной TTL/release, demo API. Данные и общий переключатель сценариев ограничены техническим владельцем демо. Сохранение требует основной сессии аккаунта (ADR-006/010).

В профиле `careStarted` передаётся независимо от `onboardingCompleted`; вход в дневник не выдаёт новые права на оборудование.

## Ограничения

Auth не владеет профилем пользователя. Секреты, TTL, cookie settings и provider URL должны приходить из конфигурации. Парсинг токена не должен открывать доступ к данным без проверки пользователя. В production refresh-cookie обязана иметь `HttpOnly`, `Secure` и `SameSite=Lax`.
