import { useId, useLayoutEffect, useRef, useState } from 'react';
import type { FormEvent, ReactNode } from 'react';
import { Star, TriangleAlert } from 'lucide-react';
import { useRetryFocus } from '../hooks/useRetryFocus';
import { useTitleRating } from '../hooks/useTitleRating';
import type { TitleRatingValue } from '../hooks/useTitleRating';
import {
  RATING_HINT,
  RATING_VALUES,
  SAVE_RATING_LABEL,
  formatRatingAverage,
  ratingStatusText,
  formatRatingCount,
  starLabel,
  thisTitle,
  titleGoneText,
} from '../lib/ratings';
import type { TitleKind } from '../lib/titleLists';
import type { RatingValue, TitleRating } from '../lib/types';
import { Button } from './Button';
import { StableLabel } from './StableLabel';

/** Etiquetas de cada botón con y sin petición en curso: mismo ancho con las dos ({@link StableLabel}). */
const SAVE_LABELS = [SAVE_RATING_LABEL, 'Guardando...'] as const;
const REMOVE_LABELS = ['Quitar mi valoración', 'Quitando...'] as const;

/** Rótulo pequeño de cada bloque («Nota media», «Tu valoración»), como los nombres de la ficha. */
const CAPTION_CLASS = 'text-xs font-semibold tracking-wider text-muted uppercase';

/** Propiedades de {@link TitleRatingSection}. */
interface Props {
  kind: TitleKind;
  id: number;
  /** Clases de la sección (su sitio en la página: banda bajo la ficha o tarjeta lateral). */
  className?: string;
}

/**
 * Valoraciones de una película o de una serie, en su página: la nota media de
 * todos («4,2 de 5 · 12 valoraciones») y «Tu valoración», con cinco estrellas.
 *
 * **Convive con «Me gusta».** El corazón de la cabecera sigue siendo lo que
 * alimenta las recomendaciones; las estrellas dan una nota que ven todos. El
 * texto bajo «Tu valoración» ({@link RATING_HINT}) lo dice, para que nadie crea
 * que una cosa sustituye a la otra. USER y ADMIN pueden valorar los dos: los
 * textos no dependen del rol.
 *
 * **Se adapta a su sitio, no a la ventana** (`@container`): en la página de una
 * película ocupa el ancho del contenido y, si cabe, pone la media y «Tu
 * valoración» en dos columnas; en la de una serie vive en la columna lateral
 * estrecha (unos 18 rem) incluso a 1920 px, y ahí van una debajo de otra.
 *
 * Estados: cargando (silueta con `role="status"`), error con «Reintentar»,
 * título que ya no existe (404: sin reintento, la página pasa a «no
 * encontrada») y listo. `useTitleRating` hace las peticiones y los avisos.
 */
export function TitleRatingSection({ kind, id, className = '' }: Props) {
  const headingId = useId();
  const value = useTitleRating(kind, id);
  const { status, rating, gone, errorMessage, reload } = value;

  let body: ReactNode;
  if (status === 'error') {
    body = gone ? (
      <p className="text-sm text-muted">{titleGoneText(kind)}.</p>
    ) : (
      <RatingError message={errorMessage} onRetry={reload} />
    );
  } else if (status === 'loading' || !rating) {
    body = <RatingSkeleton />;
  } else {
    body = (
      <div className="grid gap-6 @xl:grid-cols-2 @xl:gap-10">
        <AverageSummary kind={kind} rating={rating} />
        {/* `key`: la ruta reutiliza la página al pasar de un título a otro; la selección sin guardar no debe pasar con él. */}
        <MyRatingForm key={`${kind}:${id}`} saved={rating.userRating} value={value} />
      </div>
    );
  }

  return (
    <section aria-labelledby={headingId} className={`@container ${className}`}>
      <h2 id={headingId} className="mb-4 text-lg font-bold tracking-tight text-white">
        Valoraciones
      </h2>
      {/* tabIndex -1: si «Reintentar» desaparece al pulsarlo, el foco se queda aquí (`useRetryFocus`). */}
      <div tabIndex={-1} className="focus-ring rounded-xl">
        {body}
      </div>
    </section>
  );
}

/**
 * Nota media y número de valoraciones, o «Aún no tiene valoraciones».
 *
 * Una sola estrella rellena junto a la cifra, y no cinco rellenas en parte: la
 * cifra ya dice la nota exacta y unas estrellas a medias exigirían anchos
 * calculados en línea (`style`), que el proyecto no usa. La estrella es
 * decorativa (`aria-hidden`): el lector de pantalla lee «4,2 de 5 · 12 valoraciones».
 */
function AverageSummary({ kind, rating }: { kind: TitleKind; rating: TitleRating }) {
  const { average, count, userRating } = rating;
  return (
    <div className="min-w-0">
      <p className={CAPTION_CLASS}>Nota media</p>
      {average !== null && count > 0 ? (
        <p className="mt-2 flex flex-wrap items-baseline gap-x-2 gap-y-1">
          <Star aria-hidden="true" className="size-6 shrink-0 self-center fill-accent text-accent" />
          <span className="text-3xl font-bold text-white tabular-nums">{formatRatingAverage(average)}</span>{' '}
          <span className="text-base text-white">de 5</span>{' '}
          <span className="text-sm text-muted">
            · {formatRatingCount(count, count === 1 && userRating !== null)}
          </span>
        </p>
      ) : (
        <>
          <p className="mt-2 text-base font-semibold text-white">Aún no tiene valoraciones.</p>
          <p className="mt-1 text-sm text-muted">Sé la primera persona en puntuar {thisTitle(kind)}.</p>
        </>
      )}
    </div>
  );
}

/** Propiedades de {@link MyRatingForm}. */
interface MyRatingFormProps {
  /** Nota guardada en el servidor (`null` = sin nota). */
  saved: RatingValue | null;
  /** Estado y acciones de `useTitleRating` (lo pide la sección: un solo hook por título). */
  value: TitleRatingValue;
}

/**
 * «Tu valoración»: cinco estrellas y los botones para guardar o quitar la nota.
 *
 * **Radios nativos.** Cada estrella es un `<input type="radio">` (oculto a la
 * vista con `sr-only`, no con `display: none`, que lo sacaría del árbol de
 * accesibilidad) dentro de su `<label>`, agrupados en un `<fieldset>` con
 * `<legend>`. Así el navegador da gratis todo lo que se espera de un grupo de
 * opciones: un solo tope de tabulador, flechas para moverse, el nombre de
 * cada una («3 estrellas») y «3 de 5» en el lector de pantalla.
 *
 * **Por qué hay un botón «Guardar valoración»** y no se guarda al pulsar una
 * estrella: con el teclado, las flechas cambian la opción marcada a cada
 * pulsación, así que guardar en cada cambio mandaría varias notas al servidor
 * (y varios avisos) solo por recorrer el grupo. La selección cambia al
 * instante; lo que espera al botón es solo «guardado». La línea de estado dice
 * en todo momento qué hay guardado y qué falta por guardar.
 *
 * **Foco.** Los botones usan `pending`/`inactive` de `Button`, nunca
 * `disabled`: «Guardar» se queda (inactivo) tras guardar, sin soltar el foco.
 * «Quitar mi valoración» solo existe si hay nota, así que al quitarla
 * desaparece; si tenía el foco, este pasa a la línea de estado («Aún no le has
 * puesto nota…»), que confirma lo ocurrido, y no se pierde en `<body>`.
 *
 * El anillo de foco va en la etiqueta (la estrella), porque el radio está
 * oculto: es el mismo de `focus-ring`, aplicado con `has-focus-visible:`.
 */
function MyRatingForm({ saved, value }: MyRatingFormProps) {
  const { pending, rate, remove } = value;
  const groupName = useId();
  const hintId = useId();
  /** Estrella elegida y aún sin guardar (nunca la guardada); `undefined` = se muestra la guardada. */
  const [draft, setDraft] = useState<RatingValue | undefined>(undefined);
  /** Estrella bajo el puntero: vista previa de la nota antes de pulsar. */
  const [hovered, setHovered] = useState<RatingValue | null>(null);
  const statusRef = useRef<HTMLParagraphElement>(null);
  /**
   * `true` desde que se pulsa «Quitar mi valoración» hasta que se pinta la nota
   * quitada (lo consume el efecto de foco) o hasta que la petición falla. NO se
   * apaga al resolverse la petición: ver el comentario de `handleRemove`.
   */
  const removeRequested = useRef(false);

  const selected = draft ?? saved;
  // Comparar con `saved` cubre que la nota guardada cambie por otro lado (otra pestaña) hasta igualar la elegida.
  const unsaved = draft !== undefined && draft !== saved;
  const lit = hovered ?? selected ?? 0;

  // Tras quitar la nota, «Quitar mi valoración» desaparece. Si tenía el foco, el navegador lo suelta a <body>:
  // se lleva a la línea de estado, que dice lo que acaba de pasar. Antes de pintar, para que no se note el salto.
  // Se hace al pintar la nota quitada, y no al volver la petición: entonces el botón y el texto aún serían los de
  // antes, y el lector de pantalla leería «Tu nota guardada…» justo al quitarla. Solo si el foco se ha perdido:
  // si durante la espera el usuario se fue a otro sitio, se respeta.
  useLayoutEffect(() => {
    if (!removeRequested.current || saved !== null) return;
    removeRequested.current = false;
    const active = document.activeElement;
    if (active === null || active === document.body) statusRef.current?.focus();
  }, [saved]);

  const handleSubmit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (draft === undefined || !unsaved || pending) return;
    const chosen = draft;
    const ok = await rate(chosen);
    // Si mientras tanto se eligió otra estrella, esa sigue pendiente de guardar.
    if (ok) setDraft((current) => (current === chosen ? undefined : current));
  };

  // Una estrella elegida y sin guardar se conserva al quitar la nota: sigue siendo una elección pendiente.
  //
  // La marca solo se apaga aquí si quitar la nota FALLA (error, 404 o ya había otro cambio en vuelo): el botón
  // sigue en pantalla con el foco y no hay nada que mover. Si sale bien, la apaga el efecto de foco al pintar la
  // nota quitada. Antes se apagaba siempre al volver de `remove()`, y eso dependía del orden entre dos cosas que
  // no controlamos: `mutateAsync` se resuelve tras `onSuccess` (que ya ha escrito la caché), pero TanStack avisa a
  // los componentes con su planificador, un `setTimeout(0)` en la aplicación. El render con `saved === null`
  // llegaba DESPUÉS de apagar la marca, el efecto no hacía nada y el foco caía en <body> (WCAG 2.4.3). Así, dé
  // igual qué ocurra antes, el render que quita el botón siempre encuentra la marca encendida.
  //
  // ¿Y si sale bien pero la nota nunca llega a pintarse como quitada? Solo pasa si la sesión cambió mientras
  // tanto (`useTitleRating` no escribe la respuesta de otra sesión); entonces se vacía la caché, la sección
  // vuelve a cargar y este formulario se desmonta con la marca. Y el efecto solo mueve un foco perdido en <body>.
  const handleRemove = async () => {
    removeRequested.current = true;
    const removed = await remove();
    if (!removed) removeRequested.current = false;
  };

  return (
    <form onSubmit={(event) => void handleSubmit(event)} className="min-w-0">
      <fieldset aria-describedby={hintId} className="min-w-0">
        <legend className={CAPTION_CLASS}>Tu valoración</legend>
        <p id={hintId} className="mt-2 text-sm text-pretty text-muted">
          {RATING_HINT}
        </p>
        <div className="mt-3 flex flex-wrap gap-1" onPointerLeave={() => setHovered(null)}>
          {RATING_VALUES.map((star) => (
            <label
              key={star}
              onPointerEnter={() => setHovered(star)}
              className="relative inline-flex size-11 cursor-pointer items-center justify-center rounded-lg transition-colors duration-150 hover:bg-white/10 has-focus-visible:outline-2 has-focus-visible:outline-offset-2 has-focus-visible:outline-accent"
            >
              <input
                type="radio"
                name={groupName}
                value={star}
                checked={selected === star}
                // Volver a la estrella guardada no es un cambio: no deja nada «por guardar».
                onChange={() => setDraft(star === saved ? undefined : star)}
                className="sr-only"
              />
              <Star
                aria-hidden="true"
                className={`size-7 transition-colors duration-150 ${star <= lit ? 'fill-accent text-accent' : 'text-muted'}`}
              />
              <span className="sr-only">{starLabel(star)}</span>
            </label>
          ))}
        </div>
      </fieldset>

      <p ref={statusRef} tabIndex={-1} className="focus-ring mt-2 rounded-sm text-sm text-pretty text-white">
        {ratingStatusText(saved, unsaved ? draft : undefined)}
      </p>

      <div className="mt-4 flex flex-wrap gap-3">
        <Button type="submit" pending={pending === 'save'} inactive={!unsaved || pending === 'remove'}>
          <StableLabel current={pending === 'save' ? 'Guardando...' : SAVE_RATING_LABEL} options={SAVE_LABELS} />
        </Button>
        {saved !== null && (
          <Button
            variant="ghost"
            pending={pending === 'remove'}
            inactive={pending === 'save'}
            onClick={() => void handleRemove()}
          >
            <StableLabel current={pending === 'remove' ? 'Quitando...' : REMOVE_LABELS[0]} options={REMOVE_LABELS} />
          </Button>
        )}
      </div>
    </form>
  );
}

/**
 * Silueta mientras llegan las valoraciones: el texto lo anuncia el
 * `role="status"`; las formas son decorativas y miden lo que la sección real
 * (rótulo, cifra, cinco estrellas de 44 px y un botón), para que no salte.
 */
function RatingSkeleton() {
  const block = 'rounded-md bg-white/6';
  return (
    <div role="status">
      <span className="sr-only">Cargando valoraciones...</span>
      <div aria-hidden="true" className="grid animate-pulse gap-6 motion-reduce:animate-none @xl:grid-cols-2 @xl:gap-10">
        <div className="flex flex-col gap-3">
          <div className={`${block} h-3.5 w-24`} />
          <div className={`${block} h-9 w-40`} />
        </div>
        <div className="flex flex-col gap-3">
          <div className={`${block} h-3.5 w-28`} />
          <div className={`${block} h-10 w-full max-w-sm`} />
          <div className={`${block} h-11 w-60`} />
          <div className={`${block} h-11 w-44`} />
        </div>
      </div>
    </div>
  );
}

/**
 * Error al cargar las valoraciones: una línea con el motivo y «Reintentar»,
 * dentro de la sección (el resto de la página sigue siendo útil). Sigue las
 * reglas de `ErrorState` (`role="alert"`, foco que no se pierde al reintentar)
 * con el tamaño de una sección pequeña, como el error de las cifras del perfil.
 */
function RatingError({ message, onRetry }: { message: string; onRetry: () => void }) {
  const { retryRef, handleRetry } = useRetryFocus(onRetry);
  return (
    <div className="flex flex-wrap items-center justify-between gap-x-4 gap-y-3 rounded-xl border border-red-500/30 bg-red-950/30 px-4 py-3 sm:px-5">
      <div role="alert" className="flex min-w-0 items-start gap-3">
        <TriangleAlert aria-hidden="true" className="mt-0.5 size-5 shrink-0 text-danger" />
        <p className="text-sm leading-relaxed text-muted">
          <span className="font-semibold text-danger">No se pudieron cargar las valoraciones.</span> {message}
        </p>
      </div>
      <Button ref={retryRef} variant="outline" onClick={handleRetry}>
        Reintentar
        <span className="sr-only"> la carga de las valoraciones</span>
      </Button>
    </div>
  );
}
