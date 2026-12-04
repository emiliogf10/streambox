package com.emilio.streambox.controller;

import java.util.List;
import java.util.Set;

import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.emilio.streambox.dto.MovieRequest;
import com.emilio.streambox.dto.SeriesDetailResponse;
import com.emilio.streambox.dto.SeriesPageResponse;
import com.emilio.streambox.dto.SeriesRequest;
import com.emilio.streambox.dto.SeriesResponse;
import com.emilio.streambox.dto.TitleRatingResponse;
import com.emilio.streambox.exception.InvalidParameterException;
import com.emilio.streambox.security.AuthenticatedUser;
import com.emilio.streambox.service.MovieService;
import com.emilio.streambox.service.RatingService;
import com.emilio.streambox.service.SeriesService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Controlador REST del catálogo de series ({@code /api/series}).
 *
 * <p>
 * Las lecturas están permitidas a cualquier usuario autenticado y solo
 * muestran series <strong>con episodios</strong>: una serie vacía no sale en
 * el listado ni en la búsqueda y su detalle responde 404, igual que si no
 * existiera. Crear, modificar y borrar series es solo para administradores
 * (regla de {@code SecurityConfig}); el panel ve las series vacías a través de
 * {@link AdminSeriesController}. Los episodios se gestionan en
 * {@link EpisodeController}.
 * </p>
 */
@SecurityRequirement(name = "bearerAuth")
@RestController
@Validated
@RequestMapping("/api/series")
public class SeriesController {

    /**
     * Campos por los que se permite ordenar las series (lista blanca, como en
     * películas; las series no tienen duración).
     */
    static final Set<String> SORTABLE_FIELDS = Set.of("id", "title", "releaseYear", "createdAt");

    /** Texto OpenAPI del parámetro {@code sort} (lo comparten varios endpoints). */
    static final String SORT_DESCRIPTION = "Campo de ordenación: id, title, releaseYear o createdAt";

    /** Texto OpenAPI del parámetro {@code direction} (lo comparten varios endpoints). */
    static final String DIRECTION_DESCRIPTION =
            "Dirección de ordenación: asc (ascendente, por defecto) o desc (descendente), sin distinguir "
                    + "mayúsculas. El desempate por id sigue la misma dirección. Por ejemplo, "
                    + "sort=createdAt&direction=desc devuelve primero las series más recientes";

    /** Texto OpenAPI del 400 del alta y la edición (lo comparten los dos endpoints). */
    static final String WRITE_BAD_REQUEST_DESCRIPTION = "Los datos proporcionados no son válidos "
            + "(VALIDATION_ERROR, con un mensaje en español por campo en validationErrors), por ejemplo "
            + "si trailerUrl no es un enlace de YouTube aceptado («" + MovieRequest.TRAILER_URL_FORMAT_MESSAGE
            + "»). trailerUrl es opcional";

    private final SeriesService seriesService;
    private final RatingService ratingService;

    /**
     * Crea el controlador de series.
     *
     * @param seriesService servicio con la lógica del catálogo de series
     * @param ratingService servicio de las valoraciones (la nota media de cada serie)
     */
    public SeriesController(SeriesService seriesService, RatingService ratingService) {
        this.seriesService = seriesService;
        this.ratingService = ratingService;
    }

    /**
     * Obtiene las series visibles (con episodios) de forma paginada.
     *
     * @param page      número de página, comenzando desde 0 ({@code page × size} debe ser menor que 2.147.483.647)
     * @param size      número de series por página (1 a 100)
     * @param sort      campo de ordenación (ver {@link #SORTABLE_FIELDS})
     * @param direction dirección de ordenación: {@code asc} (por defecto) o {@code desc}
     * @return página de series
     */
    @GetMapping
    @Operation(summary = "Obtiene las series", description = "Devuelve de forma paginada las series que tienen "
            + "al menos un episodio, con sus recuentos de temporadas y episodios. Las series sin episodios "
            + "no aparecen.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Series obtenidas correctamente"),
            @ApiResponse(responseCode = "400", description = "Parámetros de paginación u ordenación inválidos"),
            @ApiResponse(responseCode = "401", description = "El usuario no está autenticado")
    })
    public SeriesPageResponse getSeries(
            @RequestParam(defaultValue = "0") @Min(value = 0, message = "La página no puede ser negativa") int page,
            @RequestParam(defaultValue = "10") @Min(value = 1, message = "El tamaño mínimo de página es 1")
            @Max(value = 100, message = "El tamaño máximo de página es 100") int size,
            @RequestParam(defaultValue = "title") @Parameter(description = SORT_DESCRIPTION) String sort,
            @RequestParam(defaultValue = "asc") @Parameter(description = DIRECTION_DESCRIPTION) String direction) {

        return SeriesPageResponse.from(seriesService.getSeries(buildPageable(page, size, sort, direction)));
    }

    /**
     * Busca series visibles combinando filtros opcionales, de forma paginada.
     *
     * @param title       texto que debe contener el título (o parecerse, si nada lo contiene; ver
     *                    {@link MovieController#TITLE_DESCRIPTION})
     * @param genreId     identificador del género
     * @param releaseYear año de estreno
     * @param page        número de página, comenzando desde 0 ({@code page × size} debe ser menor que 2.147.483.647)
     * @param size        número de series por página (1 a 100)
     * @param sort        campo de ordenación (ver {@link #SORTABLE_FIELDS})
     * @param direction   dirección de ordenación: {@code asc} (por defecto) o {@code desc}
     * @return página de series encontradas, con {@code approximate = true} si son títulos parecidos
     */
    @GetMapping("/search")
    @Operation(summary = "Busca series", description = "Busca series con episodios aplicando opcionalmente "
            + "filtros por título (contiene, sin distinguir mayúsculas ni acentos; % y _ se tratan como texto), "
            + "género y año de estreno. Los resultados se devuelven de forma paginada y ordenada. Si ninguna "
            + "serie contiene el título buscado y este tiene 5 letras o dígitos o más, se devuelven en su "
            + "lugar las series con un título parecido (tolerancia a erratas, con los mismos filtros y "
            + "siempre solo series con episodios), ordenadas por parecido en vez de por sort/direction y con "
            + "approximate: true.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Búsqueda realizada correctamente"),
            @ApiResponse(responseCode = "400", description = TitleSearchParameter.BAD_REQUEST_DESCRIPTION),
            @ApiResponse(responseCode = "401", description = "El usuario no está autenticado")
    })
    public SeriesPageResponse searchSeries(
            @RequestParam(required = false) @Parameter(description = MovieController.TITLE_DESCRIPTION)
            @Size(max = TitleSearchParameter.MAX_LENGTH, message = TitleSearchParameter.MAX_LENGTH_MESSAGE)
            @Pattern(regexp = TitleSearchParameter.NO_CONTROL_CHARACTERS,
                    message = TitleSearchParameter.NO_CONTROL_CHARACTERS_MESSAGE) String title,
            @RequestParam(required = false) Long genreId,
            @RequestParam(required = false) Integer releaseYear,
            @RequestParam(defaultValue = "0") @Min(value = 0, message = "La página no puede ser negativa") int page,
            @RequestParam(defaultValue = "10") @Min(value = 1, message = "El tamaño mínimo de página es 1")
            @Max(value = 100, message = "El tamaño máximo de página es 100") int size,
            @RequestParam(defaultValue = "title") @Parameter(description = SORT_DESCRIPTION) String sort,
            @RequestParam(defaultValue = "asc") @Parameter(description = DIRECTION_DESCRIPTION) String direction) {

        return seriesService.searchSeries(title, genreId, releaseYear, buildPageable(page, size, sort, direction));
    }

    /**
     * Obtiene el detalle de una serie visible, con sus temporadas y episodios.
     *
     * @param id identificador de la serie
     * @return la serie con sus géneros y temporadas
     */
    @GetMapping("/{id}")
    @Operation(summary = "Obtiene una serie por ID", description = "Devuelve la serie con sus géneros y sus "
            + "temporadas (cada una con sus episodios, ordenados por número). Una serie sin episodios "
            + "responde 404, igual que una inexistente.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Serie encontrada"),
            @ApiResponse(responseCode = "401", description = "El usuario no está autenticado"),
            @ApiResponse(responseCode = "404", description = "La serie no existe o no tiene episodios")
    })
    public SeriesDetailResponse getSeriesById(@PathVariable Long id) {

        return seriesService.getSeriesById(id);
    }

    /**
     * Obtiene las series similares a una dada («Series similares» de la página
     * de detalle). Gemelo de {@code GET /api/movies/{id}/similar}: mismo límite,
     * mismos mensajes y mismo criterio de orden.
     *
     * <p>
     * Devuelve una lista (no una página): es una fila de recomendaciones de
     * tamaño acotado. El orden lo decide el servidor (ver
     * {@link SeriesService#getSimilarSeries(Long, int)}), por eso no acepta
     * {@code sort}. El método se llama distinto que el de películas porque
     * springdoc usa el nombre como {@code operationId}.
     * </p>
     *
     * @param id    identificador de la serie de referencia
     * @param limit número máximo de series (1 a 24, por defecto 12)
     * @return series similares, de la más a la menos parecida, con sus recuentos
     */
    @GetMapping("/{id}/similar")
    @Operation(summary = "Obtiene series similares", description = "Devuelve, ya ordenadas de la más a la "
            + "menos parecida, las series con episodios que comparten al menos un género con la indicada (sin "
            + "incluirla), con sus recuentos de temporadas y episodios: primero las que comparten más géneros; "
            + "a igualdad, la de año de estreno más cercano; después la añadida más recientemente y, por "
            + "último, el id. Las series sin episodios no aparecen nunca. Si la serie existe pero no comparte "
            + "géneros con ninguna serie con episodios, devuelve una lista vacía. Una serie sin episodios "
            + "responde 404, igual que una inexistente.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Series similares obtenidas correctamente "
                    + "(puede ser una lista vacía)"),
            @ApiResponse(responseCode = "400", description = "El límite no es un número entero entre 1 y 24, "
                    + "o el id no es un número entero válido"),
            @ApiResponse(responseCode = "401", description = "El usuario no está autenticado"),
            @ApiResponse(responseCode = "404", description = "La serie no existe o no tiene episodios")
    })
    public List<SeriesResponse> getSimilarSeries(
            @PathVariable Long id,
            @RequestParam(defaultValue = "" + MovieService.DEFAULT_SIMILAR_LIMIT)
            @Parameter(description = "Número máximo de series: de 1 a 24 (por defecto, 12)")
            @Min(value = MovieService.MIN_SIMILAR_LIMIT, message = "El límite mínimo es 1")
            @Max(value = MovieService.MAX_SIMILAR_LIMIT, message = "El límite máximo es 24") int limit) {

        return seriesService.getSimilarSeries(id, limit);
    }

    /**
     * Obtiene las valoraciones de una serie visible: la nota media de todos,
     * cuántos la han valorado y la nota del usuario autenticado. Gemelo de
     * {@code GET /api/movies/{id}/rating}; el método se llama distinto porque
     * springdoc usa el nombre como {@code operationId}.
     *
     * <p>
     * Una serie sin episodios responde el mismo 404, con el mismo cuerpo, que
     * una inexistente, aunque tenga valoraciones guardadas: se conservan y
     * vuelven a verse si la serie recupera algún episodio.
     * </p>
     *
     * @param id        identificador de la serie
     * @param principal usuario autenticado
     * @return media (o {@code null}), recuento y nota propia (o {@code null})
     */
    @GetMapping("/{id}/rating")
    @Operation(summary = "Obtiene las valoraciones de una serie", description = "Devuelve la nota media de la "
            + "serie (de 1 a 5 estrellas, redondeada a un decimal; null si nadie la ha valorado), cuántos "
            + "usuarios la han valorado y la nota que le ha puesto el usuario autenticado (null si no la ha "
            + "valorado). Nunca muestra la nota de otro usuario. Una serie sin episodios responde 404, igual "
            + "que una inexistente.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Valoraciones obtenidas correctamente"),
            @ApiResponse(responseCode = "400", description = "El id no es un número entero válido"),
            @ApiResponse(responseCode = "401", description = "El usuario no está autenticado"),
            @ApiResponse(responseCode = "404", description = "La serie no existe o no tiene episodios")
    })
    public TitleRatingResponse getSeriesRating(
            @PathVariable Long id,
            @AuthenticationPrincipal AuthenticatedUser principal) {

        return ratingService.getSeriesRating(principal.id(), id);
    }

    /**
     * Crea una serie sin episodios (solo administradores).
     *
     * @param request datos de la serie y de sus géneros
     * @return la serie creada, con {@code seasons} vacío
     */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Crea una serie", description = "Crea una serie asociada a los géneros indicados. "
            + "Nace sin episodios, así que los usuarios no la verán hasta que se le añada el primero. "
            + "Requiere rol ADMIN.")
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "Serie creada correctamente"),
            @ApiResponse(responseCode = "400", description = WRITE_BAD_REQUEST_DESCRIPTION),
            @ApiResponse(responseCode = "401", description = "El usuario no está autenticado"),
            @ApiResponse(responseCode = "403", description = "El usuario no tiene permisos de administrador"),
            @ApiResponse(responseCode = "404", description = "Uno o más géneros no existen")
    })
    public SeriesDetailResponse createSeries(@Valid @RequestBody SeriesRequest request) {

        return seriesService.createSeries(request);
    }

    /**
     * Modifica una serie existente (solo administradores). Sus episodios no
     * cambian.
     *
     * @param id      identificador de la serie
     * @param request datos nuevos (sustituyen a los anteriores)
     * @return la serie modificada con sus temporadas
     */
    @PutMapping("/{id}")
    @Operation(summary = "Modifica una serie", description = "Actualiza los datos de una serie y sus géneros. "
            + "Los episodios no se tocan. Requiere rol ADMIN.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Serie modificada correctamente"),
            @ApiResponse(responseCode = "400", description = WRITE_BAD_REQUEST_DESCRIPTION),
            @ApiResponse(responseCode = "401", description = "El usuario no está autenticado"),
            @ApiResponse(responseCode = "403", description = "El usuario no tiene permisos de administrador"),
            @ApiResponse(responseCode = "404", description = "Serie o género no encontrado")
    })
    public SeriesDetailResponse updateSeries(
            @PathVariable Long id,
            @Valid @RequestBody SeriesRequest request) {

        return seriesService.updateSeries(id, request);
    }

    /**
     * Elimina una serie con todos sus episodios (solo administradores).
     *
     * @param id identificador de la serie
     */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Elimina una serie", description = "Elimina la serie, todos sus episodios y la retira "
            + "de las listas de todos los usuarios. Requiere rol ADMIN.")
    @ApiResponses({
            @ApiResponse(responseCode = "204", description = "Serie eliminada correctamente"),
            @ApiResponse(responseCode = "401", description = "El usuario no está autenticado"),
            @ApiResponse(responseCode = "403", description = "El usuario no tiene permisos de administrador"),
            @ApiResponse(responseCode = "404", description = "Serie no encontrada")
    })
    public void deleteSeries(@PathVariable Long id) {

        seriesService.deleteSeries(id);
    }

    /**
     * Construye la paginación con la lista blanca de campos de series (reglas
     * comunes en {@link PageableFactory}).
     *
     * @throws InvalidParameterException si el campo, la dirección o la página no están permitidos
     */
    static Pageable buildPageable(int page, int size, String sort, String direction) {

        return PageableFactory.build(page, size, sort, direction, SORTABLE_FIELDS);
    }
}
