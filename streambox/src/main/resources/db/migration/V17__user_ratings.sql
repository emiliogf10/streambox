-- ===================================================================
-- V17: valoraciones de 1 a 5 estrellas de películas y de series.
--
-- POR QUÉ
--   Cada usuario puede puntuar un título de 1 a 5 estrellas y la página del
--   título muestra la nota media y cuántas valoraciones tiene. Las estrellas
--   CONVIVEN con el «me gusta» (V8), no lo sustituyen: el corazón sigue siendo
--   la señal de las recomendaciones y las estrellas son una opinión graduada y
--   visible para todos. Por eso van en tablas propias y no en una columna de
--   user_liked_*: se puede valorar sin dar «me gusta» y al revés.
--   Acceso: repository/RatingRepository (SQL con JdbcClient, sin entidades,
--   como el progreso de la V14 y las reservas de nombre de la V13).
--
--   Una fila por (usuario, título) que se SOBRESCRIBE al cambiar de nota: no
--   es un historial de votos.
--
--   Películas y series van en dos tablas, como sus favoritos (V1, V3) y sus
--   «me gusta» (V8), y no en una sola con un "tipo": así cada fila tiene una
--   clave foránea de verdad (NOT NULL) hacia su título, la base de datos
--   garantiza la integridad y la cascada, y la clave primaria puede ser
--   (user_id, <título>_id) sin columnas opcionales.
--
-- COLUMNAS
--   * rating: SMALLINT de 1 a 5. Es el tipo más pequeño de SQL estándar que
--     admiten PostgreSQL y H2 (TINYINT no existe en PostgreSQL).
--   * created_at: cuándo valoró el título por primera vez. El upsert de la
--     aplicación no lo toca al cambiar de nota.
--   * updated_at: cuándo cambió la nota por última vez (igual a created_at si
--     nunca la cambió). Servirá para una futura sección «Tus valoraciones» del
--     perfil (lo más reciente primero).
--   Las dos fechas las pone la aplicación con su Clock (sin DEFAULT), como el
--   resto de fechas del esquema, para que los tests puedan fijarlas.
--
-- RESTRICCIONES (en la base de datos, no solo en Java)
--   * ck_*_ratings_rating: rating BETWEEN 1 AND 5. La API valida antes y
--     responde 400; esto garantiza que ningún otro camino (un script, un error
--     de programación) guarde un 0 o un 6 que estropearía la media.
--   * ck_*_ratings_created_at_not_after_updated_at: la última modificación no
--     puede ser anterior a la creación. Si dos peticiones se cruzan (dos
--     pestañas) o el reloj del servidor retrocede, el UPDATE de la aplicación
--     recorta updated_at a created_at en vez de fallar (mismo criterio que
--     finished_at en la V15).
--   No hay CHECK de «nota por defecto»: quien no ha valorado no tiene fila.
--
-- CLAVES Y BORRADO
--   * PK (user_id, movie_id) / (user_id, series_id): una nota por usuario y
--     título. La aplicación hace un «upsert»: UPDATE y, si no había fila,
--     INSERT ... ON CONFLICT DO NOTHING (y otra vez el UPDATE si otra petición
--     la creó a la vez). INSERT ... ON CONFLICT DO UPDATE no existe en H2 (ni
--     en modo PostgreSQL) y MERGE no es seguro ante dos votos simultáneos en
--     PostgreSQL (los dos pueden intentar insertar y uno falla con 23505).
--     Ver RatingRepository.
--   * ON DELETE CASCADE en las cuatro claves foráneas: borrar un usuario borra
--     sus valoraciones (la media de los títulos que puntuó se recalcula sola,
--     porque se calcula al leer) y borrar una película o una serie borra las
--     suyas. Las tablas son nuevas, así que la cascada existe también en las
--     bases adoptadas (a diferencia de user_favorite_movies, ver V1).
--   * Una serie que se queda sin episodios (oculta para los usuarios) conserva
--     sus valoraciones: la aplicación simplemente no las muestra (404).
--
-- ÍNDICES (cada uno, por la consulta que lo usa)
--   * La PK empieza por user_id: «la nota de este usuario a este título» (una
--     búsqueda exacta por las dos columnas), el UPDATE y el DELETE del upsert,
--     y la cascada al borrar un usuario. También serviría para listar las
--     valoraciones de un usuario («Tus valoraciones», pendiente).
--   * idx_movie_ratings_movie_rating (movie_id, rating) e
--     idx_series_ratings_series_rating (series_id, rating), dos usos:
--       - Resumen de un título: SELECT COUNT(*), SUM(rating) ... WHERE
--         movie_id = ?. Al llevar también rating, PostgreSQL puede responder
--         solo con el índice (index-only scan), sin visitar la tabla.
--       - Cascada al borrar un título: la PK solo sirve para buscar por su
--         PRIMERA columna; sin este índice, PostgreSQL leería la tabla entera
--         en cada borrado de una película o serie (mismo motivo que
--         idx_liked_movies_movie_id en la V8). Al empezar por <título>_id,
--         cubre esa búsqueda y no hace falta otro índice solo por título.
--     Cuesta mantenerlo en cada cambio de nota, que es una acción manual e
--     infrecuente; la página del título, que pide el resumen, se visita mucho
--     más.
--   No hay índice (user_id, updated_at): se añadirá con la sección del perfil
--   si llega a hacerse, junto con la consulta que lo use.
--
-- RIESGOS PARA DATOS EXISTENTES (incluida la base de desarrollo en Supabase)
--   - SOLO CREA dos tablas nuevas, vacías, con sus restricciones e índices. No
--     modifica ni borra ninguna fila ni columna existente; las claves foráneas
--     hacia users, movies y series no cambian esas tablas.
--   - Efecto nuevo para el futuro: borrar un usuario, una película o una serie
--     borra también sus valoraciones (intencionado).
--   - Bloqueos: crear una clave foránea toma un bloqueo breve sobre la tabla
--     referenciada (users, movies, series); al estar vacía la tabla nueva, la
--     validación es inmediata.
--   - Todo va en una transacción (Flyway; en PostgreSQL el DDL también es
--     transaccional): si algo falla, no queda ninguna de las dos tablas.
--   - Como en V3, V8, V11, V13 y V14, sin IF NOT EXISTS: ninguna base anterior
--     a Flyway tenía estas tablas, y si alguien hubiera creado a mano una con
--     otra estructura es mejor que la migración falle de forma visible.
--   - Supabase: el callback afterMigrate__close_public_api.sql cierra las dos
--     tablas a la API pública en el mismo arranque (RLS sin políticas, sin
--     permisos para anon/authenticated). No hay que añadirlas a mano a
--     docs/supabase-seguridad.sql.
--   - Vuelta atrás: una versión ANTERIOR de la aplicación sigue arrancando
--     sobre este esquema (Hibernate no valida tablas que no conoce); estas
--     tablas se quedarían sin usar.
--
-- Las sentencias de este archivo son SQL estándar: funcionan igual en
-- PostgreSQL y en H2 (modo PostgreSQL). El INSERT ... ON CONFLICT DO NOTHING
-- con el que la aplicación escribe en estas tablas NO es estándar: es
-- sintaxis de PostgreSQL que H2 admite en modo PostgreSQL.
-- ===================================================================

CREATE TABLE user_movie_ratings (
    user_id    BIGINT                   NOT NULL,
    movie_id   BIGINT                   NOT NULL,
    rating     SMALLINT                 NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_user_movie_ratings  PRIMARY KEY (user_id, movie_id),
    CONSTRAINT fk_movie_ratings_user  FOREIGN KEY (user_id)  REFERENCES users (id)  ON DELETE CASCADE,
    CONSTRAINT fk_movie_ratings_movie FOREIGN KEY (movie_id) REFERENCES movies (id) ON DELETE CASCADE,
    CONSTRAINT ck_movie_ratings_rating CHECK (rating BETWEEN 1 AND 5),
    CONSTRAINT ck_movie_ratings_created_at_not_after_updated_at CHECK (created_at <= updated_at)
);

CREATE TABLE user_series_ratings (
    user_id    BIGINT                   NOT NULL,
    series_id  BIGINT                   NOT NULL,
    rating     SMALLINT                 NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_user_series_ratings   PRIMARY KEY (user_id, series_id),
    CONSTRAINT fk_series_ratings_user   FOREIGN KEY (user_id)   REFERENCES users (id)  ON DELETE CASCADE,
    CONSTRAINT fk_series_ratings_series FOREIGN KEY (series_id) REFERENCES series (id) ON DELETE CASCADE,
    CONSTRAINT ck_series_ratings_rating CHECK (rating BETWEEN 1 AND 5),
    CONSTRAINT ck_series_ratings_created_at_not_after_updated_at CHECK (created_at <= updated_at)
);

-- Resumen de un título (COUNT y SUM solo con el índice) y cascada al borrarlo
CREATE INDEX idx_movie_ratings_movie_rating   ON user_movie_ratings (movie_id, rating);
CREATE INDEX idx_series_ratings_series_rating ON user_series_ratings (series_id, rating);
