# 3. Event catalog (`event-catalog-service`)

Manages **venues** (halls with seats), **events** (a film) and **shows** (that film, in that hall, at that time). It is a classic Spring Boot service: controller, service, repository.

The data changes rarely. Which seat is free *right now* is not decided here but in inventory.

## How the classes belong together

```
Venue  ──< Section ("Gold")  ──< Seat (C7, position x/y)
Event  ──< Show  >── Venue
            └──< ShowPrice (price per section, in paise)
```

## The main process: creating a show

[ShowService](../../event-catalog-service/src/main/java/dev/flashseat/catalog/show/service/ShowService.java), method `create`:

1. Does the event belong to this organizer? (Admins may always.)
2. Do the times make sense? Does each section have exactly one price?
3. Save the show.
4. Write `show.created` into the outbox, **with all seats and prices**, in the same transaction.

Inventory reads the message and creates one row per seat. The waiting room reads the same message and opens a queue if the show is marked as popular.

## The files

### Venues

| File | What it does |
|---|---|
| [VenueController](../../event-catalog-service/src/main/java/dev/flashseat/catalog/venue/api/VenueController.java) | `POST /api/venues` (admins), `GET /api/venues`, `GET /api/venues/{id}` |
| [VenueService](../../event-catalog-service/src/main/java/dev/flashseat/catalog/venue/service/VenueService.java) | The rules: no section name or row twice, at most 2,000 seats (the message must stay below Kafka's 1 MB) |
| [Venue](../../event-catalog-service/src/main/java/dev/flashseat/catalog/venue/domain/Venue.java) | The hall. Sections and seats are only created through it ("aggregate root") |
| [Section](../../event-catalog-service/src/main/java/dev/flashseat/catalog/venue/domain/Section.java) | A price area. Its constructor creates the seats row by row |
| [Seat](../../event-catalog-service/src/main/java/dev/flashseat/catalog/venue/domain/Seat.java) | One seat: row, number, position on the map |
| [VenueRepository](../../event-catalog-service/src/main/java/dev/flashseat/catalog/venue/repository/VenueRepository.java) | Database access. Spring writes the code |
| [CreateVenueRequest](../../event-catalog-service/src/main/java/dev/flashseat/catalog/venue/api/dto/CreateVenueRequest.java) | The JSON for creating one, with checks such as `@NotBlank` |
| [VenueResponse](../../event-catalog-service/src/main/java/dev/flashseat/catalog/venue/api/dto/VenueResponse.java) | The JSON in the answer |

### Events

| File | What it does |
|---|---|
| [EventController](../../event-catalog-service/src/main/java/dev/flashseat/catalog/event/api/EventController.java) | Create, search and read events |
| [EventService](../../event-catalog-service/src/main/java/dev/flashseat/catalog/event/service/EventService.java) | The creator becomes the owner |
| [Event](../../event-catalog-service/src/main/java/dev/flashseat/catalog/event/domain/Event.java) | The event. `organizerId` is the user id from Keycloak |
| [EventCategory](../../event-catalog-service/src/main/java/dev/flashseat/catalog/event/domain/EventCategory.java) | MOVIE, CONCERT and so on |
| [EventRepository](../../event-catalog-service/src/main/java/dev/flashseat/catalog/event/repository/EventRepository.java) | Search by category and city. `EXISTS` instead of `JOIN`, so an event with five shows appears once |
| [CreateEventRequest](../../event-catalog-service/src/main/java/dev/flashseat/catalog/event/api/dto/CreateEventRequest.java), [EventSummary](../../event-catalog-service/src/main/java/dev/flashseat/catalog/event/api/dto/EventSummary.java), [EventDetails](../../event-catalog-service/src/main/java/dev/flashseat/catalog/event/api/dto/EventDetails.java) | JSON in; short JSON for lists; full JSON with shows |

### Shows

| File | What it does |
|---|---|
| [ShowController](../../event-catalog-service/src/main/java/dev/flashseat/catalog/show/api/ShowController.java) | `POST /api/events/{id}/shows` |
| [ShowService](../../event-catalog-service/src/main/java/dev/flashseat/catalog/show/service/ShowService.java) | See above |
| [Show](../../event-catalog-service/src/main/java/dev/flashseat/catalog/show/domain/Show.java) | The show: time, sale start and end, popular or not |
| [ShowPrice](../../event-catalog-service/src/main/java/dev/flashseat/catalog/show/domain/ShowPrice.java) | Price per section. Part of the show, not an entity of its own |
| [ShowStatus](../../event-catalog-service/src/main/java/dev/flashseat/catalog/show/domain/ShowStatus.java) | SCHEDULED, CANCELLED (cancelling a show isn't built yet) |
| [ShowRepository](../../event-catalog-service/src/main/java/dev/flashseat/catalog/show/repository/ShowRepository.java) | `@EntityGraph` loads the venue in the same query (avoids N+1) |
| [CreateShowRequest](../../event-catalog-service/src/main/java/dev/flashseat/catalog/show/api/dto/CreateShowRequest.java), [ShowResponse](../../event-catalog-service/src/main/java/dev/flashseat/catalog/show/api/dto/ShowResponse.java) | JSON in and out |

### The rest

| File | What it does |
|---|---|
| [CatalogApplication](../../event-catalog-service/src/main/java/dev/flashseat/catalog/CatalogApplication.java) | Start class, with `@EnableFlashSeatMessaging` for the outbox |
| [SecurityConfig](../../event-catalog-service/src/main/java/dev/flashseat/catalog/config/SecurityConfig.java) | Reading is public, venues need ADMIN, events and shows ORGANIZER or ADMIN |
| [KafkaTopicsConfig](../../event-catalog-service/src/main/java/dev/flashseat/catalog/config/KafkaTopicsConfig.java) | Creates the topic `show.created` |
| [PageResponse](../../event-catalog-service/src/main/java/dev/flashseat/catalog/common/PageResponse.java) | Our own format for paged lists, independent of Spring |
| [application.yml](../../event-catalog-service/src/main/resources/application.yml) | Settings. Important ones below |
| [V1__create_catalog_tables.sql](../../event-catalog-service/src/main/resources/db/migration/V1__create_catalog_tables.sql) | The tables. The database checks the rules again (`CHECK`) |
| [V2__create_outbox.sql](../../event-catalog-service/src/main/resources/db/migration/V2__create_outbox.sql), [V3__create_shedlock.sql](../../event-catalog-service/src/main/resources/db/migration/V3__create_shedlock.sql), [V4__outbox_trace_parent.sql](../../event-catalog-service/src/main/resources/db/migration/V4__outbox_trace_parent.sql) | Tables for outbox and ShedLock, and the trace column |
| [Dockerfile](../../event-catalog-service/Dockerfile), [pom.xml](../../event-catalog-service/pom.xml) | Image and dependencies |

## Settings worth knowing

| Setting | Why |
|---|---|
| `ddl-auto: validate` | Flyway creates the tables. Hibernate only checks that they fit the classes |
| `open-in-view: false` | The database connection is given back when the service method ends, not when the whole request ends |
| `jdbc.batch_size: 50` | 500 seats go to the database in 10 trips, not 500 |
| `virtual.enabled: true` | Each request gets a virtual thread. Waiting for the database is cheap |

## Can you explain it?

1. What is the N+1 problem, and where do you avoid it?
2. Why are prices stored as `long` in paise?
3. Why do you return DTOs and not the entities?
4. What is Flyway for? May I change an old migration?
5. Why does the message contain all the seats instead of only the show's id?

<details><summary>Short answers</summary>

1. One query for 20 shows, then one more for the venue of each. We avoid it with `@EntityGraph` and `default_batch_fetch_size`.
2. `double` can't store 0.1 exactly. With money, such errors add up.
3. The API stays the same when a table changes, and JSON never triggers hidden database queries.
4. It runs SQL files in order, once each. Never change an old one: Flyway compares checksums and refuses to start.
5. With only an id, inventory would have to ask the catalog, and would depend on it being up.

</details>
