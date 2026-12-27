# Домен zigbee

## Назначение

Хранит пользовательские координаторы, изолированные snapshot Zigbee2MQTT, последний state, историю примитивных свойств и последний ответ на команду.

## Публичный Facade

- `farmWateringCoordinator` — проверка владельца, зарегистрированного маршрута и устройства при обмене историей полива.

`ZigbeeFacade`

- `getOverview()`
- `wateringCapabilities`, `resolveWateringExecutor`, `wateringState`
- `hasWaterMeter`, `waterMeterState`, `waterMeterHistory` — нормализация SWV/виртуального клапана; история проверяет владельца UUID и IEEE.
- `startWatering`, `stopWatering`, `isSimulatedCoordinator`
- `createCoordinator(AuthenticatedUser user, String name)`
- `isPushokAvailable`, `createPushokCoordinator`, `retryPushokPairing`
- `getPushokConnections`, `reportPushokPairing` — внутренний контракт технического worker; результат устаревшей попытки не принимается. Временный обрыв подтверждённого хаба переводит координатор в `OFFLINE`, сохраняя `ACTIVE` и доступ для восстановления; ошибки ключа требуют повторной привязки.
- `listCoordinators(AuthenticatedUser user)`
- `getCoordinator(AuthenticatedUser user, UUID coordinatorPublicId)`
- `rotateCoordinatorCredentials(AuthenticatedUser user, UUID coordinatorPublicId)`
- `archiveCoordinator(AuthenticatedUser user, UUID coordinatorPublicId)`
- `getOverview(AuthenticatedUser user, UUID coordinatorPublicId)`
- `getHistory(AuthenticatedUser user, UUID coordinatorPublicId, String ieeeAddress, String property, Integer hours)`
- `permitJoin(AuthenticatedUser user, UUID coordinatorPublicId, Integer seconds)`
- `setDeviceProperty(AuthenticatedUser user, UUID coordinatorPublicId, String ieeeAddress, String property, Object value)`
- `renameDevice(AuthenticatedUser user, UUID coordinatorPublicId, String ieeeAddress, String friendlyName)`
- `getDevicesForUser(AuthenticatedUser user)`
- `getDevicesForAutomation()`
- `getHistory(String ieeeAddress, String property, Integer hours)`
- `getHistoryForAdmin(UUID coordinatorPublicId, String ieeeAddress, String property, Integer hours)`
- `getPowerStatisticsForAutomation(Integer coordinatorId, String ieeeAddress, String stateProperty, String onValue, Integer hours, String timezone)`
- `handleMqttSnapshot(ZigbeeMqttSnapshotMessage message)`
- `seedSimulatedHistory(Integer coordinatorId, String friendlyName, Map<LocalDateTime, Map<String, Object>> history)` — порция истории DEMO/SIMULATED в порядке времени, с однократным чтением snapshot, общим отбором свойств и checkpoint, записью свойств одним параметризованным INSERT. События и свойства сохраняются в общей транзакции.
- `permitJoin(Integer seconds)`
- `setDeviceState(String ieeeAddress, String state)`
- `setDeviceProperty(String ieeeAddress, String property, Object value)`
- `renameDevice(String ieeeAddress, String friendlyName)`
- `getOldestHistoryTimestamp()`
- `compactHistoryDay(LocalDateTime fromTs, LocalDateTime toTs)`

- `controlObservation` — живое наблюдение конкретного свойства собственного устройства.
- `setOwnedAdminDeviceProperty` — техническая публикация разрешённого exposed-свойства собственного устройства администратора; ручной арбитраж выполняет AutomationFacade.

## Публичные контракты

- `ZigbeeWaterMeterData`: происхождение, времена операции и получения, литры, л/мин, дневной счётчик и проблемы отчёта. Дневные границы и точность ещё требуют проверки.

- `ZigbeeBridgeData`
- `ZigbeeBrokerCredentialGateway`
- `PushokCredentialGateway`, `PushokConnection` — создание зашифрованного доступа и конфигурация облачного worker.
- `ZigbeeCommandGateway`
- `ZigbeeCommandPublishResult`
- `ZigbeeCommandResponseData`
- `ZigbeeCoordinatorData`
- `ZigbeeCoordinatorCreated`
- `ZigbeeCoordinatorSetup`
- `ZigbeeCoordinatorStatus`
- `ZigbeeCoordinatorSummary`
- `ZigbeeDeviceData`
- `ZigbeeFeatureData`
- `ZigbeeHistoryPoint`
- `ZigbeeMqttMessageType`
- `ZigbeeMqttSnapshotMessage`
- `ZigbeeWateringData` — цель, проверенные возможности, исполнитель и живое состояние.
- `ZigbeeOverviewData`
- `ZigbeePowerStatistics`

`ZigbeeControlObservation` содержит значение, время последнего live-пакета именно с этим свойством и доступность. Retained и сообщения других свойств его не освежают.

## Владение данными

Домен владеет координатором пользователя и техническим snapshot Zigbee2MQTT: bridge info/state, список устройств, raw state, availability, command response, raw state events и индексированной историей примитивных свойств. Все записи адресуются через внутренний `coordinator_id`; IEEE и friendly name уникальны только внутри координатора. Домен не создаёт native-устройства GrowerHub и не владеет растениями.

## Используемые домены

- `pump` — проверка активной сессии перед архивированием и ротацией координатора.

## Внешние пользователи домена

- REST adapter `api`
- MQTT adapter `mqtt`
- технический adapter `pushok`
- домен `maintenance`
- домены `automation`, `pump`, `demo`

## Алгоритм работы

MQTT передаёт identity, payload и RETAIN; конверт relay v1 разобран адаптером (ADR-009). Полное имя разрешается по текущему bridge/devices; неизвестные и неоднозначные маршруты отклоняются. Retained обновляет raw snapshot, но не живое состояние, время связи или историю. Публичный state предпочитает живой JSON; lastStateAt — время измерения, без него null и неизвестная availability. История отбирает числа и переходы; статистика учитывает единицы и timezone. REST проверяет владельца, команды идут через gateway. Поливной канал определяется по exposes или записи проверки; общий ON и таймер запрещены, OFF доступен. Допуск требует UUID+IEEE+канал, hash definition, прошивку, локальный таймер и запрет продления повтором (ADR-007). Start объединяет длительность и ON, QoS 0 без retain; stop доступен после отзыва. Активный полив запрещает архивирование/ротацию. SIMULATED не имеет broker credentials и внешнего MQTT ingress; команды идут в demo, snapshots проходят общий разбор (ADR-006).

## Ограничения

Frontend не подключается к MQTT напрямую. Для ПушОка добавление и переименование выполняются в «Управляторе». История индексирует примитивы. Zigbee2MQTT получает пароль один раз; мост ПушОка хранит его с ключом хаба в AES-GCM ciphertext (ADR-008). Подтверждённый хаб принадлежит одному аккаунту; непривязанная попытка не резервирует чужой ID бессрочно. Личный каталог, включая admin, содержит только координаторы владельца. При выключенном self-service его физическая Zigbee-часть пуста; native-операции не блокируются. Общий каталог предназначен для worker и admin API. Demo не создаёт внешний доступ. Чужой UUID или IEEE возвращает тот же `404`, что неизвестный объект.
