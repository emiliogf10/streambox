# 🎬 StreamBox

[![CI](https://github.com/emiliogf10/streambox/actions/workflows/ci.yml/badge.svg)](https://github.com/emiliogf10/streambox/actions/workflows/ci.yml)
[![Seguridad](https://github.com/emiliogf10/streambox/actions/workflows/seguridad.yml/badge.svg)](https://github.com/emiliogf10/streambox/actions/workflows/seguridad.yml)
[![Docker](https://img.shields.io/badge/Docker-compose-2496ED.svg?logo=docker)](#-arrancar-con-docker-recomendado)
[![Java 21](https://img.shields.io/badge/Java-21-orange.svg?logo=openjdk)](https://www.oracle.com/java/)
[![Spring Boot 4.1](https://img.shields.io/badge/Spring%20Boot-4.1.2-brightgreen.svg?logo=springboot)](https://spring.io/projects/spring-boot)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-16+-blue.svg?logo=postgresql)](https://www.postgresql.org/)
[![JWT](https://img.shields.io/badge/JWT-JJWT%200.13.0-black.svg?logo=jsonwebtokens)](https://github.com/jwtk/jjwt)
[![OpenAPI](https://img.shields.io/badge/Swagger-OpenAPI%203-green.svg?logo=swagger)](https://swagger.io/)

**StreamBox** es una plataforma de streaming y vídeo bajo demanda (OTT) al estilo Netflix: una API RESTful en **Java 21** y **Spring Boot 4** más una SPA en **React**. Ofrece una arquitectura modular y segura para gestionar usuarios, catálogo cinematográfico, búsquedas avanzadas con especificaciones dinámicas y listas personalizadas de favoritos ("Mi Lista").

---

## 🚀 Características Principales

- **🔐 Autenticación y Autorización Stateless**:
  - Emisión y validación de tokens JWT mediante `io.jsonwebtoken (JJWT 0.13.0)`.
  - Control de acceso basado en roles (**`USER`** y **`ADMIN`**).
  - Manejadores de excepción personalizados para `401 Unauthorized` y `403 Forbidden` en formato JSON estructurado.
  - **Verificación del correo al registrarse**: enlace de un solo uso (24 h, en la base solo su SHA-256) y registro que responde siempre igual, para que nadie pueda ocupar un email ajeno ni averiguar qué emails tienen cuenta.
  - **«He olvidado mi contraseña»**: enlace de un solo uso (1 h) para elegir una contraseña nueva; al usarlo, el correo queda confirmado y se cierran todas las sesiones (así nadie puede retener un email ajeno registrándolo con su contraseña).
  - **Géneros favoritos («Tus gustos»)**: al empezar, el usuario elige entre 3 y 5 géneros y recibe recomendaciones desde el primer día (cada favorito pesa como 2 «me gusta»); se editan en el perfil.
- **🎥 Catálogo y Búsqueda Dinámica**:
  - Paginación y ordenación nativa con `Pageable` y DTOs envolventes (`MoviePageResponse`).
  - Filtrado multicriterio combinable (título insensible a mayúsculas, género y año de lanzamiento) implementado mediante **Spring Data JPA `Specification`**.
- **▶️ Reproductor integrado y «Seguir viendo»** (`/api/users/me/progress`, `/api/users/me/continue-watching`): los vídeos en archivo directo (`.mp4`, `.webm`, `.ogg`) se ven dentro de la aplicación; se guarda por dónde va cada usuario (al pausar, al salir y cada 15 s), «Reanudar» lo retoma y la primera fila del inicio muestra lo que dejó a medias, con una barra de progreso también en cada episodio. Admite **subtítulos WebVTT** opcionales por película y episodio (`subtitlesUrl`, desde el panel). El perfil muestra «Vistos recientemente» y cuánto has visto (`/api/users/me/watch-history`, `/watch-stats`); lo terminado sigue contando como visto aunque se vuelva a ver.
- **⭐ Lista de Favoritos ("Mi Lista")**:
  - Gestión integral vinculada al usuario autenticado (`/api/users/me/favorites`).
  - **«Me gusta» y recomendaciones** (`/api/users/me/likes`, `/api/users/me/recommendations`): un corazón distinto de «Mi lista» y filas «Recomendadas para ti» en el inicio, calculadas por géneros detrás de una interfaz `Recommender` pensada para poder sustituirla por una IA.
  - **Valoraciones de 1 a 5 estrellas** (`/api/users/me/ratings`, `/api/{movies|series}/{id}/rating`): cada usuario puntúa películas y series y todos ven la nota media (un decimal). Conviven con el «me gusta», que sigue siendo lo que alimenta las recomendaciones.
  - Soporte para añadir y eliminar películas por `ID` o por `título exacto`.
  - Acción de vaciado completo en una sola operación.
  - Prevención de duplicados (`409 Conflict`) y validación estricta de propiedad de recursos (prevención de IDOR).
- **🛡️ Validación y Tratamiento Global de Errores**:
  - Bean Validation declarativo (`@Valid`, `@NotBlank`, `@Size`, `@Min`, `@Max`) y validadores propios: URLs solo `https://` (o portadas propias `/covers/...`) con máximo 500 caracteres (`@HttpsUrl`), y política de contraseñas para cuentas nuevas (`@ValidPassword`: 12–64 caracteres, máximo 72 bytes por el límite de BCrypt, sin contraseñas comunes ni el usuario o el email dentro).
  - Controlador global de excepciones (`GlobalExceptionHandler`) que transforma errores de validación, reglas de negocio y fallos 404/409 en respuestas JSON uniformes.
- **📖 Documentación Interactiva OpenAPI/Swagger**:
  - Swagger UI interactivo generado con `springdoc-openapi` completamente documentado en español. Todas las respuestas de error se documentan con el esquema común `ErrorResponse` (y los 429, con la cabecera `Retry-After`).
- **🍿 Cliente Frontend Integrado (SPA OTT)**:
  - Interfaz web inmersiva tipo Netflix (Hero banner con la película más reciente, carruseles por género, "Cargar más", modales).
  - Registro e inicio de sesión (JWT), rutas protegidas con React Router y "Mi lista" de favoritos con actualización optimista.
  - **Panel de administración** (`/admin`, solo `ADMIN`): películas en tabla con buscador y paginación, alta y edición en un formulario con vista previa de la portada, borrado con confirmación, y gestión de géneros (crear, renombrar en línea y borrar si ninguna película lo usa). El enlace «Administrar» solo lo ven los administradores; el rol se consulta al servidor (`GET /api/users/me`) en cada sesión.
  - Login que avisa de los intentos que quedan antes del bloqueo de la cuenta y muestra la cuenta atrás cuando está bloqueada.
  - **Series** con temporadas y episodios: página `/series` (banner, filas por género), página propia de cada serie con selector de temporada y lista de episodios, fila «Series» en la portada, buscador que encuentra películas y series, y «Mi lista» con dos secciones. Las series sin episodios no las ven los usuarios hasta que el administrador les añade el primero. El panel de administración gestiona series y episodios.
  - **Perfil** (`/perfil`, desde «Mi perfil» en el menú de usuario): avatar, rol y «miembro desde», estadísticas de tu lista (películas, series y géneros distintos), datos de tu cuenta, los géneros que más guardas y un adelanto de «Mi lista». Solo usa datos reales; no hay historial de reproducción ni suscripciones.
  - **Página «Películas»** (`/peliculas`): banner y filas por género como en Series, más filtros por género, año y orden que se guardan en la URL (se pueden compartir y «Atrás» vuelve al filtro anterior).
  - Cliente HTTP único (`apiFetch`) con manejo uniforme de 401, 403 y 429 (cuenta atrás con `Retry-After`) y avisos (toasts) en cada acción.
  - Accesible (teclado, foco visible, modales con `<dialog>`, buscador tipo combobox, contrastes WCAG AA) y responsive (móvil, tablet y escritorio) con Tailwind v4.
  - Llamadas a la API intermediadas mediante Proxy Vite para prevenir CORS.

---

## 🛠️ Stack Tecnológico

| Componente | Tecnología |
| :--- | :--- |
| **Frontend** | React 19, Vite, TypeScript, Tailwind CSS v4, TanStack Query (caché de datos del servidor) |
| **Lenguaje Backend** | Java 21 LTS |
| **Framework** | Spring Boot 4.1.2 |
| **Módulos Spring** | Spring WebMVC, Spring Data JPA, Spring Security, Spring Validation |
| **Persistencia** | PostgreSQL (producción/local), Hibernate ORM, **Flyway** (migraciones) |
| **Testing** | JUnit 5, MockMvc, `@SpringBootTest`, H2 (en memoria), Testcontainers (PostgreSQL real); Vitest y Playwright en el frontend |
| **Seguridad** | JJWT (0.13.0), BCryptPasswordEncoder |
| **Documentación** | SpringDoc OpenAPI Starter WebMVC UI 3.1.0 |
| **Productividad** | Lombok |
| **Herramienta de Construcción** | Maven (con Wrapper `mvnw.cmd` / `mvnw`) |

---

## 🏛️ Arquitectura del Proyecto

> 📘 **Explicación detallada de cómo funciona todo por dentro** (recorrido de una petición, seguridad JWT, rate limiting, Flyway, transacciones y N+1, gestión de errores, frontend y tests): [docs/MANUAL_PROGRAMADOR.md](docs/MANUAL_PROGRAMADOR.md).

> 🧭 **Por qué está hecho así:** las decisiones de arquitectura (Spring Boot + Maven, SPA con Vite, Flyway, JWT, rate limiting, series, tests, Docker) están razonadas en los [ADR de `docs/adr/`](docs/adr/README.md).

El repositorio tiene dos proyectos independientes y la documentación:

```
streambox/                 # raíz del repositorio
├── streambox/             # Backend Spring Boot (Maven, paquete base com.emilio.streambox)
│   └── src/main/java/com/emilio/streambox/
│       ├── controller/    # Controladores REST (/api/...) y contratos HTTP
│       ├── dto/           # Objetos de transferencia de datos (Requests y Responses)
│       ├── mapper/        # Mapeadores manuales con métodos estáticos
│       ├── service/       # Lógica de negocio y transaccionalidad (@Transactional)
│       ├── repository/    # Repositorios JPA y consultas
│       ├── entity/        # Entidades de dominio mapeadas a PostgreSQL
│       ├── specification/ # Filtros dinámicos de consulta (películas y series)
│       ├── security/      # Filtros JWT, SecurityConfig, rate limiting y contraseñas
│       ├── exception/     # Excepciones de dominio y GlobalExceptionHandler
│       └── config/        # Configuración de OpenAPI
├── frontend/              # SPA React + Vite + Tailwind CSS (Interfaz OTT)
├── docs/                  # Manual del programador, plan de acción, ADR y scripts SQL
├── docker-compose.yml     # db + backend + frontend (nginx)
├── osv-scanner.toml       # Excepciones del escaneo de vulnerabilidades (con motivo y caducidad)
└── .github/               # CI, escaneo de seguridad (workflows + scripts/) y Dependabot
```

---

## 📋 Endpoints de la API

La base de todos los endpoints es `/api`.

### 1. Autenticación y Usuarios
| Método | Endpoint | Acceso | Descripción |
| :--- | :--- | :---: | :--- |
| `POST` | `/api/users` | Público | Registro: responde **202 siempre con el mismo cuerpo**, exista o no el email (no revela qué emails tienen cuenta); la cuenta queda pendiente y llega un correo con el enlace `<STREAMBOX_PUBLIC_URL>/verificar-email#token=…` (24 h). Solo un nombre de usuario ocupado da 409. Contraseña de 12 a 64 caracteres, no común y sin el usuario ni el email (400 con el motivo en `validationErrors.password`) |
| `POST` | `/api/auth/email-verification` | Público | Confirma el correo con el token del enlace (`{"token"}`): 204 (no inicia sesión); 400 `INVALID_VERIFICATION_TOKEN` si no existe, caducó o ya se usó; 429 por IP |
| `POST` | `/api/auth/email-verification/resend` | Público | Pide otro enlace (`{"email"}`): 202 siempre igual; solo envía si la cuenta está pendiente (3 correos/h y 1/min por cuenta, en silencio); 429 por IP |
| `POST` | `/api/auth/password-reset` | Público | «He olvidado mi contraseña» (`{"email"}`): 202 siempre igual, exista o no la cuenta; si la hay, envía un enlace `<STREAMBOX_PUBLIC_URL>/restablecer-contrasena#token=…` (1 h, un solo uso; pedir otro invalida el anterior; 3 correos/h y 1/min por cuenta, en silencio); 400 si el email está mal formado; 429 por IP (5/h) |
| `POST` | `/api/auth/password-reset/confirm` | Público | Fija la contraseña nueva (`{"token", "newPassword"}`): 204 sin cookies (no inicia sesión; deja el correo confirmado, invalida los enlaces pendientes y cierra todas las sesiones); 400 `INVALID_RESET_TOKEN` si el token no existe, caducó o ya se usó; 400 `VALIDATION_ERROR` en `newPassword` si no cumple la política (el token sigue valiendo); 429 por IP (20/15 min) |
| `GET` | `/api/auth/captcha` | Público | Configuración del CAPTCHA (Cloudflare Turnstile) para el frontend: `{"enabled": true, "siteKey": "…"}` o `{"enabled": false, "siteKey": null}`; nunca la clave secreta. Con el CAPTCHA activado, el registro exige siempre `captchaToken` y el login solo con señales de ataque (400 `CAPTCHA_REQUIRED`/`CAPTCHA_INVALID`, 503 `CAPTCHA_UNAVAILABLE`) |
| `POST` | `/api/auth/login` | Público | Autenticación mediante email y contraseña; 204 sin cuerpo con tres cookies HttpOnly: `streambox_token` (JWT de acceso, 15 min), `streambox_refresh` (refresh token, `Path=/api/auth`) y `streambox_device` (cookie de dispositivo firmada, `Path=/api/auth`, 30 días; ver «Cookie de dispositivo» más abajo). Un fallo responde 401 con `remainingAttempts`; al 5.º, 429 `ACCOUNT_LOCKED`. Una cuenta con el correo sin confirmar recibe **el mismo 401** aunque la contraseña sea correcta (y cuenta como intento), para no revelar qué emails tienen cuenta; la interfaz muestra entonces la pista de confirmar el correo |
| `POST` | `/api/auth/refresh` | Público (cookie `streambox_refresh`) | Renueva la sesión sin contraseña: 204 con un JWT nuevo y el refresh token rotado. Exige `X-Requested-With: StreamBox` (403 `CSRF_REJECTED`); 401 `SESSION_EXPIRED` si el refresh no sirve (reutilizar uno ya rotado revoca la sesión); 429 por IP |
| `POST` | `/api/auth/logout` | Público | Revoca la sesión del refresh token de la cookie y borra las dos cookies; 204 (403 `CSRF_REJECTED` sin `X-Requested-With: StreamBox`) |
| `GET` | `/api/users/me` | `USER`, `ADMIN` | Consulta los datos del usuario autenticado (incluido `avatar`: la clave de su icono o `null`) |
| `PATCH` | `/api/users/me` | `USER`, `ADMIN` | Cambia el nombre de usuario (`username`) y/o el icono de perfil (`avatar`: una de las 12 claves o `null` para volver a la inicial; si falta, no cambia); el email, el rol y la contraseña no se cambian aquí (400); 409 si el nombre está en uso |
| `PUT` | `/api/users/me/password` | `USER`, `ADMIN` | Cambia la contraseña (`{"currentPassword","newPassword"}`): 204 con cookies nuevas; cierra todas las demás sesiones al momento (también sus JWT de acceso); 400 `CURRENT_PASSWORD_INCORRECT`; 429 tras 5 fallos en 15 min |
| `POST` | `/api/auth/logout-all` | `USER`, `ADMIN` | Cierra la sesión en todos los dispositivos, incluido este (revoca todas las sesiones y borra las cookies; los JWT de acceso ya emitidos dejan de valer al momento); 204 |
| `GET` | `/api/users` | `ADMIN` | Lista todos los usuarios registrados (la regla es por ruta: cualquier método salvo el `POST` de registro, `HEAD` incluido, exige `ADMIN`) |

### 2. Mi Lista (Favoritos del Usuario)
| Método | Endpoint | Acceso | Descripción |
| :--- | :--- | :---: | :--- |
| `GET` | `/api/users/me/favorites` | `USER`, `ADMIN` | Obtiene las películas en la lista del usuario actual |
| `POST` | `/api/users/me/favorites/{movieId}` | `USER`, `ADMIN` | Añade una película a la lista por su ID |
| `POST` | `/api/users/me/favorites/by-title?title=...` | `USER`, `ADMIN` | Añade una película a la lista por coincidencia de título |
| `DELETE` | `/api/users/me/favorites/{movieId}` | `USER`, `ADMIN` | Elimina una película de la lista por su ID |
| `DELETE` | `/api/users/me/favorites/by-title?title=...` | `USER`, `ADMIN` | Elimina una película de la lista por coincidencia de título |
| `DELETE` | `/api/users/me/favorites` | `USER`, `ADMIN` | Vacía por completo la lista del usuario actual |
| `GET` | `/api/users/me/likes/movies` · `/api/users/me/likes/series` | `USER`, `ADMIN` | Títulos que le gustan al usuario («la vi y me gustó»), lo más reciente primero (solo series con episodios) |
| `PUT` / `GET` | `/api/users/me/progress/movies/{movieId}` · `/api/users/me/progress/episodes/{episodeId}` | `USER`, `ADMIN` | Guardar (`{positionSeconds, durationSeconds}`, 204) o leer (200, o 204 si aún no lo ha empezado) por dónde va en una película o un episodio. 409 `NO_VIDEO_AVAILABLE` si el título no tiene vídeo |
| `GET` | `/api/users/me/progress/series/{seriesId}` | `USER`, `ADMIN` | Progreso de los episodios empezados de una serie (barras de la página de la serie) |
| `GET` | `/api/users/me/continue-watching?limit=` | `USER`, `ADMIN` | «Seguir viendo»: lo que tiene a medias (sin lo terminado ni lo que no tiene vídeo; una tarjeta por serie; `limit` 1–24) |
| `DELETE` | `/api/users/me/continue-watching/movies/{movieId}` · `/api/users/me/continue-watching/series/{seriesId}` | `USER`, `ADMIN` | Quitar de «Seguir viendo» (en una serie, el progreso de todos sus episodios); 204 idempotente |
| `GET` | `/api/users/me/watch-history?limit=` · `/api/users/me/watch-stats` | `USER`, `ADMIN` | Historial del perfil: «Vistos recientemente» (una entrada por película y por serie, terminadas o no; `limit` 1–24, por defecto 12) y cifras (películas y episodios vistos alguna vez, tiempo visto aproximado) |
| `PUT` / `DELETE` | `/api/users/me/likes/movies/{movieId}` · `/api/users/me/likes/series/{seriesId}` | `USER`, `ADMIN` | Da o quita un «me gusta» (204, idempotentes; el `PUT` da 404 si el título no existe o la serie no tiene episodios) |
| `PUT` / `DELETE` | `/api/users/me/ratings/movies/{movieId}` · `/api/users/me/ratings/series/{seriesId}` | `USER`, `ADMIN` | Pone o cambia (`{"rating": 1..5}`) o quita tu valoración; 200 con el resumen actualizado `{average, count, userRating}` (el `DELETE` es idempotente); 404 si el título no existe o la serie no tiene episodios |
| `GET` | `/api/users/me/recommendations?limit=12` | `USER`, `ADMIN` | Recomendaciones por géneros de lo que te gusta y de tus géneros favoritos (cada favorito pesa como 2 «me gusta»; `limit` 1–24): `{ basis, movies, series }` con `basis` = `NONE` \| `GENRES` \| `LIKES` \| `GENRES_AND_LIKES`; sin favoritos ni «me gusta», `NONE` y listas vacías |
| `GET` | `/api/users/me/genres` | `USER`, `ADMIN` | «Tus gustos»: tus géneros favoritos que tienen títulos, por nombre |
| `GET` | `/api/users/me/genres/options` | `USER`, `ADMIN` | Géneros que se pueden elegir (con alguna película o serie visible) |
| `PUT` | `/api/users/me/genres` | `USER`, `ADMIN` | Sustituye tus favoritos (`{"genreIds"}`): lista vacía o entre 3 y 5 distintos; 400 `VALIDATION_ERROR` en `genreIds`. Siempre cierra la pregunta de bienvenida |

### 3. Catálogo de Películas
| Método | Endpoint | Acceso | Descripción |
| :--- | :--- | :---: | :--- |
| `GET` | `/api/movies` | `USER`, `ADMIN` | Catálogo paginado (`page`, `size`, `sort`, `direction=asc\|desc`; por defecto `title` ascendente) |
| `GET` | `/api/movies/{id}` | `USER`, `ADMIN` | Detalle completo de una película y sus géneros |
| `GET` | `/api/movies/{id}/similar` | `USER`, `ADMIN` | Películas similares (más géneros en común, luego año más cercano), como lista; `limit` 1–24, por defecto 12 |
| `GET` | `/api/series/{id}/similar` | `USER`, `ADMIN` | Series similares, con el mismo criterio; solo series con episodios (una serie sin episodios da el mismo 404 que una inexistente); `limit` 1–24, por defecto 12 |
| `GET` | `/api/movies/{id}/rating` · `/api/series/{id}/rating` | `USER`, `ADMIN` | Nota media (`average`, un decimal, `null` sin votos), número de valoraciones (`count`) y tu nota (`userRating`); en series, el mismo 404 para una inexistente y una sin episodios |
| `GET` | `/api/movies/search` | `USER`, `ADMIN` | Búsqueda filtrada (`title`, `genreId`, `releaseYear`) paginada, con `sort` y `direction` como el catálogo |
| `POST` | `/api/movies` | `ADMIN` | Alta de nueva película con asignación de géneros (`imageUrl`: `https://` o `/covers/archivo`; `videoUrl` **opcional**, `https://`; `trailerUrl` **opcional**, solo YouTube, se guarda como `https://www.youtube.com/watch?v=<id>`; `backdropUrl` **opcional**, imagen horizontal 16:9 para el banner, `https://` o `/covers/archivo`; máximo 500 caracteres; vacío = sin valor y un `PUT` sin el campo lo borra) |
| `PUT` | `/api/movies/{id}` | `ADMIN` | Modificación de datos y géneros de una película |
| `DELETE` | `/api/movies/{id}` | `ADMIN` | Eliminación de película (desvincula automáticamente de favoritos) |

### 4. Géneros Cinematográficos
| Método | Endpoint | Acceso | Descripción |
| :--- | :--- | :---: | :--- |
| `GET` | `/api/genres` | `USER`, `ADMIN` | Lista completa de géneros disponibles. Con `?withTitles=movies` o `?withTitles=series`, solo los que tienen al menos una película o una serie visible (con episodios), ordenados por nombre (los filtros de `/peliculas` y `/series`) |
| `POST` | `/api/genres` | `ADMIN` | Alta de nuevo género cinematográfico (409 `GENRE_ALREADY_EXISTS` si el nombre ya existe) |
| `PUT` | `/api/genres/{id}` | `ADMIN` | Renombrar un género (mismas reglas de nombre que el alta) |
| `DELETE` | `/api/genres/{id}` | `ADMIN` | Eliminar un género (409 `GENRE_IN_USE` si alguna película o serie lo usa) |

### 5. Series y episodios
| Método | Endpoint | Acceso | Descripción |
| :--- | :--- | :---: | :--- |
| `GET` | `/api/series` | `USER`, `ADMIN` | Catálogo paginado de series **con episodios** (`page`, `size`, `sort` = `title`/`releaseYear`/`createdAt`/`id`, `direction`) |
| `GET` | `/api/series/search` | `USER`, `ADMIN` | Búsqueda por `title`, `genreId` y `releaseYear`, paginada |
| `GET` | `/api/series/{id}` | `USER`, `ADMIN` | Detalle con temporadas y episodios ordenados (404 si no existe o no tiene episodios) |
| `POST` | `/api/series` | `ADMIN` | Alta de una serie (título, sinopsis, años, portada `https://` o `/covers/...`, `backdropUrl` opcional —imagen horizontal del banner, mismas reglas que la portada—, géneros y `trailerUrl` opcional de YouTube) |
| `PUT` / `DELETE` | `/api/series/{id}` | `ADMIN` | Edición / borrado (el borrado arrastra episodios y listas de favoritos) |
| `POST` | `/api/series/{id}/episodes` | `ADMIN` | Alta de un episodio (`videoUrl` opcional; `imageUrl` opcional, imagen propia 16:9 con las reglas de la portada; sin ella se usa la de la serie; 409 `EPISODE_ALREADY_EXISTS` si la temporada y el número ya existen) |
| `PUT` / `DELETE` | `/api/series/{id}/episodes/{episodeId}` | `ADMIN` | Edición / borrado de un episodio |
| `GET` | `/api/admin/series`, `/api/admin/series/{id}` | `ADMIN` | Vistas de gestión: incluyen las series aún sin episodios |
| `GET` | `/api/admin/genres` | `ADMIN` | Géneros con cuántas películas y series los usan (también las series sin episodios): el panel desactiva «Borrar» si alguno los usa |
| `GET` / `DELETE` | `/api/users/me/favorites/series` | `USER`, `ADMIN` | Series de «Mi lista» / vaciarlas |
| `POST` / `DELETE` | `/api/users/me/favorites/series/{seriesId}` | `USER`, `ADMIN` | Añadir / quitar una serie de «Mi lista» |

> **Si usas Supabase:** al arrancar la app, Flyway aplica `V3` (crea las tablas de series) y un *callback* propio (`db/callback/postgresql/afterMigrate__close_public_api.sql`) cierra automáticamente todas las tablas de `public` a la API pública de Supabase (RLS sin políticas y sin permisos para `anon`/`authenticated`). Ya no hace falta ejecutar `docs/supabase-seguridad.sql` a mano; queda como respaldo. Ojo: actúa sobre **todas** las tablas del esquema `public` de ese proyecto y el primer arranque lo aplica (sin tocar datos); si el proyecto aloja otra app que use la Data API, quita el callback con `spring.flyway.locations=classpath:db/migration`. Revisa el log de arranque: un `WARNING` de ese callback significa que algo sigue abierto.

### 6. Operación
| Método | Endpoint | Acceso | Descripción |
| :--- | :--- | :---: | :--- |
| `GET` | `/actuator/health` | Público | Estado de la aplicación y de la base de datos |

---

## 🐳 Arrancar con Docker (recomendado)

Levanta **la aplicación completa** (PostgreSQL + Mailpit + backend + frontend) con un solo comando. Solo necesitas [Docker Desktop](https://www.docker.com/products/docker-desktop/); no hace falta tener Java, Node ni PostgreSQL instalados.

```bash
cp .env.example .env          # en PowerShell: Copy-Item .env.example .env
# Edita .env y rellena POSTGRES_PASSWORD y JWT_SECRET (y ADMIN_EMAIL/ADMIN_PASSWORD si quieres un administrador)
docker compose up -d --build  # la primera vez tarda ~2 min en construir las imágenes
```

Abre **http://localhost:8088**. Comandos útiles:

| Comando | Para qué |
| :--- | :--- |
| `docker compose ps` | Estado de los cuatro servicios (deben salir `healthy`) |
| `docker compose logs -f backend` | Ver los logs del backend (también `frontend` o `db`) |
| `docker compose down` | Parar todo **conservando** los datos |
| `docker compose down -v` | Parar todo y **borrar** la base de datos |
| `docker compose up -d --build` | Reconstruir tras cambiar el código |
| `docker compose -f docker-compose.yml -f docker-compose.captcha.yml up -d` | Con el CAPTCHA activado (exige `STREAMBOX_CAPTCHA_SITE_KEY` y `STREAMBOX_CAPTCHA_SECRET_KEY` en `.env`; da salida a Internet solo al backend) |

Cómo está montado:

- **Cuatro contenedores.** `db` (PostgreSQL 16), `backend` (Spring Boot, perfil `prod`), `frontend` (nginx, que sirve la SPA y reenvía `/api` al backend) y `mailpit` (bandeja de correo de pruebas: los correos del registro se ven en **http://localhost:8025**).
- **Para entrar con una cuenta nueva:** regístrate, abre http://localhost:8025, abre el enlace del correo y pulsa «Confirmar mi correo».
- **Dos puertos publicados**, ambos solo en tu propio equipo: `127.0.0.1:8088` (la app) y `127.0.0.1:8025` (Mailpit). La base de datos y el backend no se publican.
- **Seguridad.** Los cuatro contenedores se ejecutan sin root, con el sistema de archivos de solo lectura. nginx añade la CSP y las cabeceras de seguridad.
- **Puerto ocupado:** cámbialo con `STREAMBOX_PORT` en el `.env`.
- **Tus credenciales de desarrollo no entran.** Las imágenes nunca incluyen `application-local.properties`, así que Docker no se conecta a tu base de Supabase: usa su propia base, que vive en el volumen `streambox_db-data`.

> **⚠️ Si tienes `JWT_SECRET` definido en tu sistema** (variable de entorno de Windows), ese valor **gana** al del `.env`. Si no es el que quieres, bórralo de la terminal antes de arrancar: `Remove-Item Env:JWT_SECRET` en PowerShell o `unset JWT_SECRET` en bash.

Más detalle en el [manual](docs/MANUAL_PROGRAMADOR.md), capítulo 4.6.

---

## ⚙️ Configuración y Ejecución (sin Docker, para desarrollar)

### Requisitos Previos
- **JDK 21** o superior instalado y configurado en el `PATH`.
- Instancia de **PostgreSQL** en ejecución en `localhost:5432` con una base de datos creada llamada `streambox`.

### Variables de Entorno
Configura las siguientes variables de entorno en tu sistema o en tu IDE:

| Variable | Descripción | Valor por Defecto / Ejemplo |
| :--- | :--- | :--- |
| `JWT_SECRET` | Clave secreta para firmar los tokens JWT (**obligatoria**). Texto de **al menos 32 caracteres**; la aplicación no arranca si es más corta. Genera una con `openssl rand -base64 48` | — |
| `STREAMBOX_AUTH_COOKIE_SECURE` | Atributo `Secure` de las cookies `streambox_token`, `streambox_refresh` y `streambox_device` (HttpOnly, SameSite=Strict). `true` por defecto; el `docker-compose.yml` la pone a `false` porque sirve HTTP en localhost (con el perfil `prod`, el arranque lo avisa con un `WARN`). **Ponla a `true` si sirves por HTTPS** | `true` |
| `JWT_ACCESS_TOKEN_TTL` | Vida del token de acceso (JWT de la cookie `streambox_token`), formato de duración de Spring Boot (`15m`, `900s`). Mayor que 0 y como mucho `1h`. La sesión larga la mantiene el refresh token (`streambox_refresh`): 7 días por uso y 30 como mucho desde el login (`streambox.auth.refresh.*`) | `15m` |
| `ADMIN_EMAIL`, `ADMIN_PASSWORD` | Opcionales. Si ambas están definidas, al arrancar se crea el primer administrador (si no existe ya). Al crearlo, la contraseña debe cumplir la política del registro (12–64 caracteres, no común, sin el usuario ni el email) o la aplicación no arranca; si ya existe, no se valida. **`ADMIN_EMAIL` debe ser un buzón tuyo** (o uno que no reciba correo, como `admin@streambox.local`): la cuenta ADMIN también se recupera con «He olvidado mi contraseña», así que quien controle ese buzón puede ser administrador | — |
| `ADMIN_USERNAME` | Opcional. Nombre de usuario del administrador inicial | `admin` |
| `STREAMBOX_HTTP_MAX_REQUEST_BODY` | Tamaño máximo del cuerpo de una petición; por encima, 413 `PAYLOAD_TOO_LARGE`. Mayor que 0 y como mucho `10MB`. nginx aplica el mismo límite (`client_max_body_size`): si lo cambias, cambia los dos | `64KB` |
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | Solo perfil `prod`: conexión a PostgreSQL | — |
| `STREAMBOX_PUBLIC_URL` | URL de la web para los enlaces de los correos (obligatoria en `prod`; nunca se toma de la cabecera `Host`) | `http://localhost:5173` (Docker: `http://localhost:8088`) |
| `STREAMBOX_CAPTCHA_ENABLED` | Activa el CAPTCHA (Cloudflare Turnstile) en el registro y en el login con señales de ataque. **Activado por defecto en `prod`** (sin las claves no arranca; para quitarlo, `false` explícito). `docker compose` lo fija a `false`; para activarlo, añade `-f docker-compose.captcha.yml` | `false` (`prod`: `true`) |
| `STREAMBOX_CAPTCHA_SITE_KEY`, `STREAMBOX_CAPTCHA_SECRET_KEY` | Claves de Turnstile (la de sitio es pública; la secreta, nunca en git). Para pruebas, las de Cloudflare: `1x00000000000000000000AA` y `1x0000000000000000000000000000000AA` | — |
| `STREAMBOX_CAPTCHA_ALLOWED_HOSTNAMES` | Dominios que debe devolver Cloudflare para aceptar un token (vacío = no se comprueba, con un aviso al arrancar) | — |
| `SPRING_MAIL_HOST`, `SPRING_MAIL_PORT` (y `SPRING_MAIL_USERNAME`, `SPRING_MAIL_PASSWORD`) | Servidor SMTP. Obligatorio en `prod` (sin él no arranca); en `dev`, si falta, los correos (con el enlace de confirmación) se escriben en la consola del backend (línea de `LoggingEmailSender`) | — (Docker: Mailpit, `mailpit:1025`) |
| `STREAMBOX_EMAIL_FROM` | Remitente de los correos | `StreamBox <no-reply@streambox.local>` |
| `STREAMBOX_EMAIL_PASSWORD_RESET_TTL` | Vida del enlace de «He olvidado mi contraseña» (entre `5m` y `24h`; fuera de ese rango la aplicación no arranca). Si la cambias, cambia también los textos que dicen «1 hora» (`frontend/src/lib/passwordReset.ts` y la descripción del OpenAPI) | `1h` |
| `STREAMBOX_MAIL_STARTTLS_REQUIRED` | Solo `prod`: exige STARTTLS al hablar con el SMTP (la contraseña SMTP y los enlaces no viajan en claro). El `docker-compose.yml` la pone a `false` porque Mailpit no tiene TLS y el correo no sale de su red interna | `true` |
| `MAILPIT_PORT` | Solo Docker: puerto de la web de Mailpit (siempre en `127.0.0.1`) | `8025` |

### Perfiles de Spring

| Perfil | Cuándo | Qué hace |
| :--- | :--- | :--- |
| `dev` (por defecto) | Desarrollo local | Esquema gestionado por Flyway (Hibernate solo valida), SQL visible en el log, Swagger activado |
| `prod` | Producción (`SPRING_PROFILES_ACTIVE=prod`) | logs en formato JSON (ECS), sin SQL en logs, Swagger desactivado, errores sin detalles. Requiere `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`, `JWT_SECRET`, `STREAMBOX_PUBLIC_URL`, `SPRING_MAIL_HOST` y las claves del CAPTCHA (o `STREAMBOX_CAPTCHA_ENABLED=false`) |
| `test` | Lo activan los tests (`@ActiveProfiles("test")`) | H2 en memoria y un secreto JWT fijo de pruebas: **no necesitas definir `JWT_SECRET` para ejecutar los tests** |

> **Conexión a la base de datos.** Copia `streambox/src/main/resources/application-local.properties.example` como `application-local.properties` (en la misma carpeta, ignorado en Git) y rellénalo con tu conexión: **PostgreSQL local** (opción A, la URL por defecto es `localhost:5432/streambox`) o **Supabase** (opción B, con la cadena *Session pooler*; después ejecuta `docs/supabase-seguridad.sql`, ver el [manual](docs/MANUAL_PROGRAMADOR.md), sección 4.5). Ahí también puedes fijar el secreto JWT. Los tests no usan ese archivo: tienen su propia base H2 en memoria.

### Base de datos y migraciones

El esquema lo gestiona **Flyway** (`streambox/src/main/resources/db/migration`). Al arrancar se aplican las migraciones pendientes y Hibernate solo **valida** que las entidades coinciden con las tablas (`ddl-auto=validate`).

- Para cambiar el modelo: modifica la entidad **y** añade una migración nueva (`V<N+1>__descripcion.sql`, hoy la última es `V9`). Nunca edites una migración ya aplicada: Flyway lo detecta y no arranca.
- Una base de datos creada antes de Flyway (con `ddl-auto=update`) se adopta automáticamente: `V1` es idempotente.
- Para crear el primer administrador define `ADMIN_EMAIL` y `ADMIN_PASSWORD` (el registro público siempre crea usuarios `USER`).

### Comprobaciones de salud (Actuator)

| Endpoint | Acceso | Para qué sirve |
| :--- | :---: | :--- |
| `GET /actuator/health` | Público | Estado general (`UP` / `DOWN`), incluye la conexión a la base de datos |
| `GET /actuator/health/liveness` | Público | El proceso está vivo (para reiniciarlo si deja de responder) |
| `GET /actuator/health/readiness` | Público | Listo para recibir tráfico (para balanceadores y orquestadores) |

Solo se exponen `health` e `info`; el resto de endpoints de Actuator (`env`, `beans`, `heapdump`...) no existen. La salud nunca muestra detalles (solo el estado), para no revelar la infraestructura. `/actuator/info` requiere token.

### Protección contra abuso

| Protección | Valor por defecto | Respuesta |
| :--- | :--- | :--- |
| Intentos de login por IP | 10 por minuto | `429` `RATE_LIMIT_EXCEEDED` + `Retry-After` |
| Registros por IP | 5 por hora | `429` `RATE_LIMIT_EXCEEDED` + `Retry-After` |
| Confirmaciones del correo por IP | 20 cada 15 min | `429` `RATE_LIMIT_EXCEEDED` + `Retry-After` |
| Reenvíos del correo por IP | 5 por hora | `429` `RATE_LIMIT_EXCEEDED` + `Retry-After` |
| Peticiones de «He olvidado mi contraseña» por IP | 5 por hora | `429` `RATE_LIMIT_EXCEEDED` + `Retry-After` |
| Confirmaciones de contraseña nueva por IP | 20 cada 15 min | `429` `RATE_LIMIT_EXCEEDED` + `Retry-After` |
| Escrituras personales por usuario (`POST`/`PUT`/`PATCH`/`DELETE` bajo `/api/users/me`: valoraciones, «me gusta», progreso, favoritos, gustos, perfil; **no** el cambio de contraseña, que tiene los suyos) | 60 por minuto (`STREAMBOX_SECURITY_RATE_LIMIT_USER_WRITES_MAX_REQUESTS`) | `429` `RATE_LIMIT_EXCEEDED` + `Retry-After` |
| Cambios de contraseña por usuario | 5 fallos con la contraseña actual y 10 intentos en total cada 15 min (`STREAMBOX_SECURITY_RATE_LIMIT_PASSWORD_CHANGE_ATTEMPTS_MAX_REQUESTS`) | `429` `RATE_LIMIT_EXCEEDED` + `Retry-After` |
| Cuenta bloqueada tras logins fallidos | 5 fallos en 15 min (los fallos previos responden 401 con `remainingAttempts`: 4, 3, 2, 1) | `429` `ACCOUNT_LOCKED` + `Retry-After` |

**Cookie de dispositivo.** Para que nadie pueda dejar fuera al titular fallando su login a propósito, un login correcto entrega la cookie `streambox_device`, firmada por el servidor (HMAC-SHA256 con una clave derivada del `JWT_SECRET`; sin variable nueva). Desde ese navegador, la cuenta tiene su propio contador de 5 fallos en 15 minutos: el bloqueo que provoquen otros no le afecta, desde cualquier red y aunque el backend se reinicie. Deja de valer al cerrar sesión en todos los dispositivos, cambiar o restablecer la contraseña o confirmar el correo. Vida configurable con `streambox.security.device-cookie.ttl` (30 días). Ver el [ADR 0014](docs/adr/0014-cookie-de-dispositivo.md) y el capítulo 11.2 bis del manual.

**IP conocida.** Como respaldo para quien entra sin esa cookie, y para que nadie pueda mantener bloqueada la cuenta de otra persona (ni la del administrador) fallando su login a propósito, el bloqueo no se aplica a una IP desde la que ya se inició sesión con éxito con esa cuenta: esa IP tiene su propio contador de 5 fallos en 15 minutos y sus fallos no bloquean a nadie más. Se recuerdan hasta 5 IPs por cuenta durante 30 días (`lockout.max-known-ips`, `lockout.known-ip-ttl`). Los contadores tienen un tope de claves (`streambox.security.rate-limit.max-keys`, 100 000 por contador; al llenarse se olvida la clave más antigua) y las direcciones IPv6 se agrupan por `/64`. Detalle y limitaciones en el capítulo 11 del manual.

Configurable en `streambox.security.rate-limit.*` (`application.properties`). Los contadores están en memoria: con varias réplicas de la aplicación cada una lleva su propia cuenta. Detrás de un proxy inverso el perfil `prod` activa `server.forward-headers-strategy=native` para ver la IP real del cliente.

### Ejecución en Local

Sitúate en el subdirectorio del proyecto backend:

```bash
cd streambox
```

Compilar y verificar sintaxis:
```bash
# Windows
.\mvnw.cmd compile

# Linux / macOS
./mvnw compile
```

Ejecutar la batería de tests automatizados (utiliza base de datos H2 en memoria):
```bash
# Windows
.\mvnw.cmd test

# Linux / macOS
./mvnw test
```

Además de H2, hay tests contra **PostgreSQL real** (paquete `com.emilio.streambox.postgres`: migraciones de Flyway, adopción de una base existente, favoritos con concurrencia real y diferencias de orden/búsqueda del catálogo). Usan Testcontainers (imagen `postgres:16`, un único contenedor compartido):

- **Con Docker en marcha** se ejecutan en el mismo `mvnw test` (la primera vez descarga la imagen; después añaden unos 25 s).
- **Sin Docker se omiten** (aparecen como *skipped*) y la suite termina igualmente en `BUILD SUCCESS`: no hace falta Docker para desarrollar.
- Solo los de PostgreSQL: `.\mvnw.cmd test "-Dtest=Postgres*"`. Sin ellos: `.\mvnw.cmd test "-Dtest=!Postgres*"`.

**Tests del frontend** (desde `frontend/`):
```bash
npm run test       # Vitest + Testing Library: lógica (cliente de API, validación, catálogo) y componentes; unos 15 s
npm run test:e2e   # Playwright: flujos completos en un navegador real (Chromium); unos 60 s
```
- Los E2E levantan **su propio backend** (puerto 8099, base de datos H2 en memoria, perfil aislado) y su propio Vite (puerto 5199), siembran 25 películas por la API y lo cierran todo al terminar. **No usan** tu base de datos ni los puertos 8080 y 5173, así que puedes tenerlos abiertos.
- La primera vez hay que descargar el navegador: `npx playwright install chromium` (unos 325 MB comprimidos, se instala fuera del repositorio).
- Para generar capturas de pantalla (375, 768 y 1280 px) y revisarlas a ojo: `E2E_SCREENSHOTS_DIR=<carpeta> npx playwright test capturas` (en PowerShell: `$env:E2E_SCREENSHOTS_DIR='C:\temp\screens'; npx playwright test capturas`).
- Nota técnica: `spring-boot:run -Dspring-boot.run.useTestClasspath=true` añade las dependencias de test (H2) pero **no** carga `application-test.properties`; por eso el E2E configura todo por variables de entorno.

Iniciar el servidor de desarrollo (necesita `JWT_SECRET` y la conexión a la base de datos de `application-local.properties`, ver arriba):
```bash
# Windows (PowerShell)
$env:JWT_SECRET = "<texto de al menos 32 caracteres>"
.\mvnw.cmd spring-boot:run

# Linux / macOS
JWT_SECRET="<texto de al menos 32 caracteres>" ./mvnw spring-boot:run
```

Una vez levantada la aplicación, la API estará disponible en `http://localhost:8080`.

### Ejecución del Frontend (React + Vite)
Requiere **Node.js 24** (la versión del CI) y el backend arrancado en el 8080. En una nueva terminal, sitúate en el directorio `frontend/`:
```bash
cd frontend
npm install   # solo la primera vez (o en CI: npm ci)
npm run dev
```
La aplicación web estará disponible en `http://localhost:5173`; Vite reenvía `/api` al backend en `localhost:8080`, por eso no hace falta configurar CORS. Otros comandos: `npm run build` (comprobación de tipos + empaquetado), `npm run lint` (oxlint), `npm run test` (Vitest) y `npm run test:e2e` (Playwright).

Estructura de `frontend/src/`: `pages/` (Home, Películas, Series, Mi lista, Perfil, Login, Registro y `admin/`), `components/`, `context/` (sesión, avisos, favoritos), `hooks/`, `lib/` (cliente de API, tipos, utilidades). Las portadas de ejemplo están en `public/covers/`; para que las películas de tu base de datos las usen, ejecuta a mano el script opcional `docs/portadas-locales.sql` (explicado en su cabecera). Para ver el reproductor con vídeos y subtítulos reales, el script opcional `docs/catalogo-demostracion.sql` añade tres películas libres de la Blender Foundation (Big Buck Bunny, Sintel y Tears of Steel, CC BY 3.0, alojadas en Wikimedia Commons): instrucciones y créditos en [`docs/demo/README.md`](docs/demo/README.md).


### Documentación Interactiva (Swagger UI)
Accede a la interfaz interactiva para explorar y probar los endpoints:
- **Swagger UI**: [http://localhost:8080/swagger-ui.html](http://localhost:8080/swagger-ui.html)
- **OpenAPI JSON**: [http://localhost:8080/v3/api-docs](http://localhost:8080/v3/api-docs)
- **Especificación versionada y colección de Postman**: [`docs/api/`](docs/api/README.md) (`openapi.yaml`, colección con tests y entorno local listos para importar).

---

## 🧪 Estrategia de Testing

El proyecto cuenta con suites de pruebas de integración (`*IntegrationTest`) que validan:
- Flujo completo de registro, login y consumo de endpoints autenticados con la cookie de sesión (o Bearer).
- Control de acceso RBAC (rechazo 403 a usuarios convencionales en rutas de administración).
- Comportamiento de validación Bean Validation y mapeo de excepciones en `GlobalExceptionHandler`.
- Operaciones idempotentes y casos límite en listas de favoritos.
- Paginación y búsqueda con casos límite (página fuera de rango, comodines, acentos y `ñ`, parámetros inválidos que nunca acaban en 500).
- Comportamiento real de PostgreSQL (Testcontainers) y flujos completos del frontend (Vitest y Playwright), descritos arriba.

### Integración continua (GitHub Actions)

Cada `push` a `main` y cada pull request ejecutan [`.github/workflows/ci.yml`](.github/workflows/ci.yml), con cuatro trabajos en paralelo:

| Job | Qué comprueba |
| :--- | :--- |
| `backend` | Toda la suite de Maven, **incluidos los tests contra PostgreSQL real** (los runners traen Docker) |
| `frontend` | `build`, `lint` y Vitest |
| `e2e` | Los flujos completos con Playwright (Chromium) |
| `docker` | Construye las dos imágenes, levanta el stack con `docker compose` y hace una prueba de humo (CSP, 401 de la API, login del administrador) |

Ningún job necesita secretos del repositorio. [Dependabot](.github/dependabot.yml) propone cada lunes las actualizaciones de Maven, npm, GitHub Actions e imágenes Docker, agrupadas y en pull requests que pasan por el mismo CI.

**Escaneo de seguridad** ([`.github/workflows/seguridad.yml`](.github/workflows/seguridad.yml)): en cada `push` a `main`, en cada pull request y **cada lunes** (una vulnerabilidad nueva aparece sin que cambie el código):

| Job | Qué comprueba | ¿Rompe el CI? |
| :--- | :--- | :--- |
| `npm-audit` | Vulnerabilidades conocidas en `frontend/package-lock.json` | Sí: altas o críticas en producción; críticas en desarrollo |
| `osv` | [OSV-Scanner](https://google.github.io/osv-scanner/) sobre Maven (con las dependencias transitivas) y npm | Sí, con cualquier vulnerabilidad **y también si el escaneo no llega a terminar** (p. ej. Maven Central caído: nunca da verde sin haber analizado). Las excepciones van en [`osv-scanner.toml`](osv-scanner.toml) y un paso previo exige en cada una motivo y caducidad de 90 días como máximo |
| `codeql` | Análisis estático de Java, TypeScript y los propios workflows | No: sus avisos aparecen en la pestaña *Security* |

---

## 🤖 Desarrollo asistido con Claude Code

El proyecto está preparado para trabajar con [Claude Code](https://claude.com/claude-code):

- **`CLAUDE.md`** (raíz): contexto y reglas del proyecto que Claude lee al empezar: arquitectura, convenciones, comandos, reglas de Flyway y de seguridad, cómo ejecutar los tests y dónde está el plan de acción.
- **`.claude/agents/`**: un equipo de agentes con un **orquestador** como sesión principal (se activa con `.claude/settings.json`). El orquestador divide cada petición en subtareas y delega en el especialista adecuado; una tarea de una sola área (por ejemplo, solo frontend) va directa a su agente:

| Agente | Función |
| :--- | :--- |
| `orchestrator` | Principal: divide la petición, delega, ordena dependencias, verifica los resultados y actualiza el plan |
| `backend` | Controladores, servicios, DTOs, mappers, excepciones y sus tests |
| `database` | Entidades JPA, migraciones Flyway, índices, restricciones y rendimiento de consultas |
| `security` | JWT, roles, rate limiting, ownership de recursos y configuración segura |
| `qa` | Revisión independiente y tests del backend y del frontend (Vitest y Playwright); nunca código de producción |
| `frontend` | React, Vite y Tailwind: UI/UX, accesibilidad y consumo de la API |
| `graphify` | Solo para el grafo de conocimiento: extrae conceptos y relaciones de la documentación cuando se actualiza el grafo (`/graphify --update`); escribe únicamente en `graphify-out/` |

Un subagente no puede lanzar a otros, por eso el orquestador se ejecuta como sesión principal y los demás son sus especialistas. Para trabajar sin delegar basta con pedirlo ("hazlo tú directamente") o quitar `agent` de `.claude/settings.json`.
