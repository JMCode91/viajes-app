package com.app.viajes.service.impl;

import com.app.viajes.dto.ParadaViajeDTO;
import com.app.viajes.dto.TraduccionRequestDTO;
import com.app.viajes.dto.TraduccionResponseDTO;
import com.app.viajes.dto.ViajeRequestDTO;
import com.app.viajes.dto.ViajeResponseDTO;
import com.app.viajes.dto.request.ActividadIaDTO;
import com.app.viajes.dto.request.DiaIaDTO;
import com.app.viajes.dto.request.IaGuardarViajeRequestDTO;
import com.app.viajes.dto.request.IaPromptRequestDTO;
import com.app.viajes.dto.request.IaRegenerarActividadRequestDTO;
import com.app.viajes.dto.response.IaItinerarioResponseDTO;
import com.app.viajes.exception.DatosInvalidosException;
import com.app.viajes.exception.IaException;
import com.app.viajes.exception.UsuarioNoEncontradoException;
import com.app.viajes.exception.ViajeNoEncontradoException;
import com.app.viajes.model.Actividad;
import com.app.viajes.model.Viaje;
import com.app.viajes.model.enums.IdiomaDestino;
import com.app.viajes.model.enums.TipoActividad;
import com.app.viajes.repository.ActividadRepository;
import com.app.viajes.repository.UsuarioRepository;
import com.app.viajes.repository.ViajeRepository;
import com.app.viajes.service.IaService;
import com.app.viajes.service.ViajeService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import java.util.concurrent.atomic.AtomicInteger;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Implementacion del servicio de generacion de itinerarios con la API de Google Gemini
 * (modelo gemini-3.6-flash). Al guardar el itinerario generado, cada actividad se
 * enriquece con el {@code googlePlaceId} oficial via la API de Google Places (Text
 * Search). Las API keys se inyectan desde las propiedades 'gemini.api.key' y
 * 'google.places.api.key' (deben sobrescribirse via variable de entorno en produccion;
 * la de Places reutiliza la de Gemini como fallback).
 */
@Service
public class IaServiceImpl implements IaService {

    private static final Logger log = LoggerFactory.getLogger(IaServiceImpl.class);
    private static final String GEMINI_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.6-flash:generateContent";
    private static final String PLACES_TEXT_SEARCH_ENDPOINT = "https://maps.googleapis.com/maps/api/place/textsearch/json";
    private static final String GOOGLE_TRANSLATE_ENDPOINT = "https://translation.googleapis.com/language/translate/v2";

    private static final int LIMITE_DEMO_GEMINI_DIA = 5;
    private static final int LIMITE_DEMO_GUARDAR_IA_DIA = 3;
    private static final int LIMITE_DEMO_TRADUCCION_DIA = 15;

    private volatile LocalDate fechaContadorDemo = LocalDate.now();
    private final AtomicInteger contadorDemoGemini = new AtomicInteger(0);
    private final AtomicInteger contadorDemoGuardarIa = new AtomicInteger(0);
    private final AtomicInteger contadorDemoTraduccion = new AtomicInteger(0);
    /** Plantilla del prompt que pide a Gemini el itinerario estructurado por dias
     *  junto con las paradas (ciudades/destinos) geolocalizadas de la ruta. */
    private static final String PROMPT_ITINERARIO = """
            Eres un experto planificador de viajes. Genera un itinerario de viaje \
            para %s desde el %s hasta el %s (un total de %d dias) con la tematica: %s.

            %s

            ACTUA COMO UN GEOCODER: Es OBLIGATORIO incluir la latitud y longitud GPS \
            real y precisa en grados decimales (por ejemplo 35.6585, 139.7454).

            Responde UNICAMENTE con un JSON valido, sin markdown, sin texto adicional \
            y sin comentarios. El JSON debe ser un objeto con exactamente dos claves, \
            'paradas' e 'itinerario', con esta estructura exacta:
            {"paradas": [{"nombreCiudad": "Tokio", "latitud": 35.6762, "longitud": 139.6503, "fechaLlegada": "2026-09-01", "fechaSalida": "2026-09-05"}], "itinerario": [{"dia": 1, "titulo": "Titulo del dia", "actividades": [{"hora": "09:00", "titulo": "Titulo de la actividad", "lugar": "Nombre exacto del sitio, Ciudad", "latitud": 35.6585, "longitud": 139.7454, "rating": 4.7, "horario": "10:00 - 20:00", "descripcion": "Descripcion breve de la actividad"}]}]}

            El array 'paradas' debe tener UNA entrada por cada ciudad o destino de la \
            ruta, en orden de visita. Cada entrada con estos campos: 'nombreCiudad' \
            (nombre de la ciudad), 'latitud' y 'longitud' (coordenadas GPS aproximadas \
            del centro de la ciudad en grados decimales, por ejemplo Tokio 35.6762, \
            139.6503) y 'fechaLlegada'/'fechaSalida' en formato ISO 8601 (YYYY-MM-DD) \
            dentro del rango del viaje. Distribuye las fechas segun los detalles del \
            viajero: la primera parada comienza el %s, la ultima termina el %s y las \
            paradas intermedias se suceden sin huecos ni solapamientos (la fecha de \
            salida de una ciudad coincide o precede a la fecha de llegada de la \
            siguiente).

            El array 'itinerario' debe tener exactamente %d elementos (uno por dia), \
            cada uno con esta estructura exacta:
            [{"dia": 1, "titulo": "Titulo del dia", "actividades": [{"hora": "09:00", "titulo": "Titulo de la actividad", "lugar": "Nombre exacto del sitio, Ciudad", "latitud": 35.6585, "longitud": 139.7454, "rating": 4.7, "horario": "10:00 - 20:00", "descripcion": "Descripcion breve de la actividad"}]}]

            El campo 'hora' debe tener formato HH:MM (por ejemplo "09:30"). El campo \
            'lugar' debe ser el nombre exacto del sitio seguido de la ciudad y el pais \
            para que pueda geolocalizarse en el mapa. Los campos 'latitud' y 'longitud' \
            deben ser numericos y corresponder a las coordenadas GPS reales del lugar. \
            Incluye un campo numerico para la valoracion (ej. 'rating') estimado entre \
            1.0 y 5.0 basado en la popularidad real del lugar. En el campo 'horario', \
            devuelve ÚNICAMENTE las horas de apertura y cierre estimadas para la \
            actividad en formato 'HH:MM - HH:MM' (ejemplo: '10:00 - 20:00'). NO \
            incluyas nombres de días de la semana ni texto adicional. Las actividades \
            deben ser realistas, variadas y con horarios aproximados. Incluye siempre al \
            menos 3 actividades por dia.
            """;

    /** Plantilla del prompt que pide a Gemini una actividad alternativa. */
    private static final String PROMPT_REGENERAR_ACTIVIDAD = """
            Eres un experto planificador. El viajero va a %s con temática %s. A las %s \
            tenía planeado '%s', pero quiere una alternativa totalmente diferente para esa \
            misma franja horaria. Devuelve ÚNICAMENTE un JSON, sin markdown, con este \
            formato exacto: {"hora": "%s", "titulo": "Nuevo título", "lugar": "Nombre, \
            Ciudad, País", "latitud": 0.0, "longitud": 0.0, "rating": 4.5, "horario": \
            "HH:MM - HH:MM", "descripcion": "..."}
            """;

    private final String apiKey;
    private final String googlePlacesApiKey;
    private final String googleApiKey;
    private final RestClient restClient;
    private final RestClient placesRestClient;
    private final RestClient translateRestClient;
    private final ObjectMapper objectMapper;
    private final ViajeService viajeService;
    private final ViajeRepository viajeRepository;
    private final UsuarioRepository usuarioRepository;
    private final ActividadRepository actividadRepository;

    public IaServiceImpl(@Value("${gemini.api.key:}") String apiKey,
                         @Value("${google.places.api.key:}") String googlePlacesApiKey,
                         @Value("${google.api.key:}") String googleApiKey,
                         ObjectMapper objectMapper,
                         ViajeService viajeService,
                         ViajeRepository viajeRepository,
                         UsuarioRepository usuarioRepository,
                         ActividadRepository actividadRepository) {
        this.apiKey = apiKey;
        this.googlePlacesApiKey = googlePlacesApiKey;
        this.googleApiKey = googleApiKey;
        this.restClient = RestClient.builder()
                .baseUrl(GEMINI_ENDPOINT)
                .build();
        this.placesRestClient = RestClient.builder()
                .baseUrl(PLACES_TEXT_SEARCH_ENDPOINT)
                .build();
        this.translateRestClient = RestClient.builder()
                .baseUrl(GOOGLE_TRANSLATE_ENDPOINT)
                .build();
        this.objectMapper = objectMapper;
        this.viajeService = viajeService;
        this.viajeRepository = viajeRepository;
        this.usuarioRepository = usuarioRepository;
        this.actividadRepository = actividadRepository;
    }

    @Override
    public IaItinerarioResponseDTO generarItinerario(IaPromptRequestDTO request) {
        verificarConfiguracionGemini();
        verificarLimiteDemo(contadorDemoGemini, LIMITE_DEMO_GEMINI_DIA,
        "Has alcanzado el limite diario de generaciones con IA en la cuenta demo. Registrate gratis para uso ilimitado.");
        validarFechas(request.fechaInicio(), request.fechaFin());
        

        String texto = ejecutarLlamadaGemini(
                construirPrompt(request),
                "No se pudo generar el itinerario en este momento");
        return new IaItinerarioResponseDTO(limpiarJson(texto));
    }

    @Override
    @Transactional
    public ViajeResponseDTO guardarViajeGenerado(IaGuardarViajeRequestDTO request, UUID usuarioId) {
        verificarLimiteDemo(contadorDemoGuardarIa, LIMITE_DEMO_GUARDAR_IA_DIA,
        "Has alcanzado el limite diario de viajes IA guardados en la cuenta demo. Puedes seguir creando viajes manualmente o registrarte gratis.");
        // Verifica que el usuario autenticado exista en la base de datos.
        usuarioRepository.findById(usuarioId)
                .orElseThrow(() -> new UsuarioNoEncontradoException(
                        "Usuario autenticado no encontrado"));

        List<ParadaViajeDTO> paradas = request.paradas();

        // Las fechas globales del viaje se derivan de las paradas geolocalizadas
        // (minimo de llegadas, maximo de salidas), igual que hace el frontend en
        // la creacion manual. Sin paradas, se conservan las fechas del viajero.
        LocalDate fechaInicio = request.fechaInicio();
        LocalDate fechaFin = request.fechaFin();
        if (paradas != null && !paradas.isEmpty()) {
            fechaInicio = paradas.stream()
                    .map(ParadaViajeDTO::fechaLlegada)
                    .min(Comparator.naturalOrder())
                    .orElse(fechaInicio);
            fechaFin = paradas.stream()
                    .map(ParadaViajeDTO::fechaSalida)
                    .max(Comparator.naturalOrder())
                    .orElse(fechaFin);
        }
        validarFechas(fechaInicio, fechaFin);

        // Crea el viaje con las fechas reales del viajero y asocia al usuario
        // autenticado como PROPIETARIO. ViajeService.crearViaje resuelve el usuario
        // desde el SecurityContext (mismo usuario autenticado que se valido arriba).
        // Las paradas viajan en el request: ViajeService las mapea a ParadaViaje,
        // vincula cada una al viaje (parada.setViaje) y las persiste en cascada
        // junto al viaje (cascade ALL).
        ViajeResponseDTO viajeCreado = viajeService.crearViaje(new ViajeRequestDTO(
                "Viaje a " + request.destino() + " (IA)",
                fechaInicio,
                fechaFin,
                BigDecimal.ZERO,
                paradas));

        Viaje viaje = viajeRepository.findById(viajeCreado.id())
                .orElseThrow(() -> new ViajeNoEncontradoException("Viaje no encontrado"));

        // Guarda una actividad por cada item del itinerario generado.
        for (DiaIaDTO dia : request.itinerario()) {
            LocalDate fechaDia = fechaInicio.plusDays(dia.dia() - 1L);
            for (ActividadIaDTO item : dia.actividades()) {
                actividadRepository.save(construirActividad(viaje, item, fechaDia));
            }
        }

        return viajeCreado;
    }

    @Override
    public ActividadIaDTO regenerarActividad(IaRegenerarActividadRequestDTO request) {

        verificarConfiguracionGemini();
        verificarLimiteDemo(contadorDemoGemini, LIMITE_DEMO_GEMINI_DIA,
        "Has alcanzado el limite diario de generaciones con IA en la cuenta demo. Registrate gratis para uso ilimitado.");
        

        String json = limpiarJson(ejecutarLlamadaGemini(
                construirPromptRegenerarActividad(request),
                "No se pudo regenerar la actividad en este momento"));
        return parsearActividad(json);
    }
    @SuppressWarnings("unchecked")
    @Override
    public TraduccionResponseDTO traducirTexto(TraduccionRequestDTO request) {

        verificarLimiteDemo(contadorDemoTraduccion, LIMITE_DEMO_TRADUCCION_DIA,
        "Has alcanzado el limite diario de traducciones en la cuenta demo. Registrate gratis para uso ilimitado.");
        if (!StringUtils.hasText(googleApiKey)) {
            throw new IaException("El servicio de traduccion no esta configurado (falta google.api.key)");
        }

        // Valida y normaliza el idioma destino (incluye Español/es). El idioma de
        // origen NO se envia como query param 'source': la Google Cloud
        // Translation API lo autodetecta, permitiendo la traduccion bidireccional
        // (ej. escuchar Japones y pasarlo a Español).
        IdiomaDestino idiomaDestino;
        try {
            idiomaDestino = IdiomaDestino.desdeCodigo(request.idiomaDestino());
        } catch (IllegalArgumentException ex) {
            throw new DatosInvalidosException(ex.getMessage());
        }

        try {
            log.info("Llamando a la Google Cloud Translation API con la API key enmascarada: {}",
                    enmascararApiKey(googleApiKey));

            Map<String, Object> respuesta = translateRestClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .queryParam("key", googleApiKey)
                            .queryParam("q", request.texto())
                            .queryParam("target", idiomaDestino.getCodigo())
                            .queryParam("format", "text")
                            .build())
                    .retrieve()
                    .body(Map.class);

            // La Google Cloud Translation API no devuelve pronunciacion (romaji),
            // por lo que el campo se deja como cadena vacia.
            return new TraduccionResponseDTO(extraerTextoTraducido(respuesta), "");
        } catch (IaException ex) {
            throw ex;
        } catch (HttpStatusCodeException ex) {
            logErrorHttp("Google Translation", ex);
            throw new IaException("No se pudo traducir el texto en este momento", ex);
        } catch (Exception ex) {
            log.error("Error al llamar a la Google Cloud Translation API. Mensaje exacto: {}",
                    ex.getMessage(), ex);
            throw new IaException("No se pudo traducir el texto en este momento", ex);
        }
    }

    private String enmascararApiKey(String apiKey) {
        if (apiKey == null || apiKey.isEmpty()) {
            return "(vacia o null)";
        }
        if (apiKey.length() < 8) {
            return apiKey.charAt(0) + "...";
        }
        return apiKey.substring(0, 4) + "...";
    }

    /**
     * Ejecuta la llamada a Gemini capturando las excepciones externas y
     * traduciendolas a una {@link IaException} controlada del dominio.
     */
    private String ejecutarLlamadaGemini(String prompt, String mensajeError) {
        try {
            return llamarGemini(prompt);
        } catch (IaException ex) {
            throw ex;
        } catch (HttpStatusCodeException ex) {
            logErrorHttp("Gemini", ex);
            throw new IaException(mensajeError, ex);
        } catch (Exception ex) {
            log.error("Error al llamar a la API de Gemini. Mensaje exacto: {}", ex.getMessage(), ex);
            throw new IaException(mensajeError, ex);
        }
    }

    private void verificarConfiguracionGemini() {
        if (!StringUtils.hasText(apiKey)) {
            throw new IaException("El servicio de IA no esta configurado (falta gemini.api.key)");
        }
    }

    @SuppressWarnings("unchecked")
    private String llamarGemini(String prompt) {
        log.info("Llamando a la API de Gemini con la API key enmascarada: {}",
                enmascararApiKey(apiKey));

        Map<String, Object> respuesta = restClient.post()
                .uri(uriBuilder -> uriBuilder.queryParam("key", apiKey).build())
                .contentType(MediaType.APPLICATION_JSON)
                .body(construirCuerpoGemini(prompt))
                .retrieve()
                .body(Map.class);

        return extraerTextoGemini(respuesta);
    }

    private Map<String, Object> construirCuerpoGemini(String prompt) {
        return Map.of(
                "contents", List.of(
                        Map.of("parts", List.of(Map.of("text", prompt)))));
    }

    /**
     * Navega por la estructura de la respuesta de Gemini (candidates -> content
     * -> parts -> text) validando cada nivel y devolviendo el texto generado.
     */
    @SuppressWarnings("unchecked")
    private String extraerTextoGemini(Map<String, Object> respuesta) {
        if (respuesta == null) {
            log.error("Gemini devolvio una respuesta vacia (body null)");
            throw new IaException("Gemini no devolvio respuesta");
        }

        List<Map<String, Object>> candidatos =
                (List<Map<String, Object>>) respuesta.get("candidates");
        if (candidatos == null || candidatos.isEmpty()) {
            log.error("Gemini no devolvio candidatos. Cuerpo recibido: {}", respuesta);
            throw new IaException("Gemini no devolvio candidatos");
        }

        Map<String, Object> contenido = (Map<String, Object>) candidatos.get(0).get("content");
        if (contenido == null) {
            log.error("Gemini no devolvio contenido. Cuerpo recibido: {}", respuesta);
            throw new IaException("Gemini no devolvio contenido");
        }

        List<Map<String, Object>> partes = (List<Map<String, Object>>) contenido.get("parts");
        if (partes == null || partes.isEmpty()) {
            log.error("Gemini no devolvio partes de texto. Cuerpo recibido: {}", respuesta);
            throw new IaException("Gemini no devolvio partes de texto");
        }

        Object texto = partes.get(0).get("text");
        if (texto == null) {
            log.error("Gemini no devolvio texto. Cuerpo recibido: {}", respuesta);
            throw new IaException("Gemini no devolvio texto");
        }
        return texto.toString();
    }

    /**
     * Navega por la estructura de la respuesta de Google Translation
     * (data -> translations -> translatedText) validando cada nivel.
     */
    @SuppressWarnings("unchecked")
    private String extraerTextoTraducido(Map<String, Object> respuesta) {
        if (respuesta == null) {
            log.error("Google Translation devolvio una respuesta vacia (body null)");
            throw new IaException("No se pudo traducir el texto en este momento");
        }

        Map<String, Object> data = (Map<String, Object>) respuesta.get("data");
        if (data == null) {
            log.error("Google Translation no devolvio 'data'. Cuerpo recibido: {}", respuesta);
            throw new IaException("No se pudo traducir el texto en este momento");
        }

        List<Map<String, Object>> traducciones =
                (List<Map<String, Object>>) data.get("translations");
        if (traducciones == null || traducciones.isEmpty()) {
            log.error("Google Translation no devolvio traducciones. Cuerpo recibido: {}", respuesta);
            throw new IaException("No se pudo traducir el texto en este momento");
        }

        Object textoTraducido = traducciones.get(0).get("translatedText");
        if (textoTraducido == null) {
            log.error("Google Translation devolvio un translatedText nulo. Cuerpo recibido: {}", respuesta);
            throw new IaException("No se pudo traducir el texto en este momento");
        }
        return textoTraducido.toString();
    }

    private void logErrorHttp(String servicio, HttpStatusCodeException ex) {
        log.error("{} devolvio un error HTTP {} ({}) al llamar a la API: {}",
                servicio,
                ex.getStatusCode().value(),
                ex.getStatusCode(),
                ex.getResponseBodyAsString());
    }

    /**
     * Deserializa la actividad generada por Gemini a {@link ActividadIaDTO}.
     * Un JSON malformado lanza una {@link IaException} con el JSON recibido.
     */
    private ActividadIaDTO parsearActividad(String json) {
        try {
            return objectMapper.readValue(json, ActividadIaDTO.class);
        } catch (Exception ex) {
            log.error("No se pudo parsear la actividad generada. JSON recibido: {}", json);
            throw new IaException("No se pudo interpretar la actividad generada", ex);
        }
    }

    /**
     * Mapea un item del itinerario IA a una entidad {@link Actividad} persistible,
     * aplicando solo los campos opcionales que Gemini haya devuelto (null-safe).
     */
    private Actividad construirActividad(Viaje viaje, ActividadIaDTO item, LocalDate fechaDia) {
        Actividad actividad = new Actividad();
        actividad.setViaje(viaje);
        actividad.setTitulo(item.titulo());
        actividad.setTipoActividad(TipoActividad.OTRO);

        LocalDateTime inicio = fechaDia.atTime(parseHoraActividad(item.hora()));
        actividad.setFechaHoraInicio(inicio);
        actividad.setFechaHoraFin(inicio.plusHours(1));

        // El lugar exacto (nombre del sitio, ciudad y pais) alimenta el campo
        // 'direccion', que el frontend geolocaliza en el mapa.
        actividad.setDireccion(item.lugar());

        // Campos opcionales (null-safe): si Gemini no los devuelve, se omiten.
        if (item.latitud() != null) {
            actividad.setLatitud(item.latitud());
        }
        if (item.longitud() != null) {
            actividad.setLongitud(item.longitud());
        }
        if (item.rating() != null) {
            actividad.setRating(item.rating());
        }
        if (item.horario() != null && !item.horario().isBlank()) {
            actividad.setHorarios(item.horario());
        }

        // Enriquece la actividad con el googlePlaceId oficial confiando en el
        // motor de busqueda real de Google (textsearch recibe la cadena completa
        // del lugar generada por la IA como query). Si la busqueda falla, la
        // actividad se guarda igualmente como lugar custom.
        actividad.setGooglePlaceId(buscarGooglePlaceId(item.lugar()));
        actividad.setNotas(item.descripcion());
        return actividad;
    }

    private String construirPrompt(IaPromptRequestDTO request) {
        long numDias = ChronoUnit.DAYS.between(request.fechaInicio(), request.fechaFin()) + 1;
        return PROMPT_ITINERARIO.formatted(
                request.destino(),
                request.fechaInicio(),
                request.fechaFin(),
                numDias,
                request.tematica(),
                construirInstruccionDetalles(request.detallesAdicionales()),
                request.fechaInicio(),
                request.fechaFin(),
                numDias);
    }

    private String construirInstruccionDetalles(String detallesAdicionales) {
        String detalles = StringUtils.hasText(detallesAdicionales) ? detallesAdicionales.trim() : "";
        return "DETALLES IMPORTANTES DEL VIAJERO: " + detalles + ". (Si esta vacio, ignorarlo)";
    }

    private String construirPromptRegenerarActividad(IaRegenerarActividadRequestDTO request) {
        return PROMPT_REGENERAR_ACTIVIDAD.formatted(
                request.destino(),
                request.tematica(),
                request.hora(),
                request.actividadActual(),
                request.hora());
    }

    private void validarFechas(LocalDate fechaInicio, LocalDate fechaFin) {
        if (fechaInicio != null && fechaFin != null && fechaFin.isBefore(fechaInicio)) {
            throw new DatosInvalidosException(
                    "La fecha de fin no puede ser anterior a la fecha de inicio");
        }
    }

    private LocalTime parseHoraActividad(String hora) {
        try {
            return LocalTime.parse(hora);
        } catch (DateTimeParseException | NullPointerException ex) {
            log.warn("Hora invalida '{}' en el itinerario generado por IA; se usa 09:00", hora);
            return LocalTime.of(9, 0);
        }
    }

    /**
     * Busca el {@code place_id} oficial de un lugar en la API de Google Places
     * (textsearch/json), enviando la cadena completa del lugar generada por la
     * IA como {@code query} y confiando en el motor de busqueda real de Google.
     * Devuelve {@code results[0].place_id} o {@code null} si la busqueda falla,
     * la API no esta configurada o el nombre esta vacio. Nunca lanza: cualquier
     * error (HTTP o parsing) se maneja y devuelve {@code null} para que el
     * guardado del viaje nunca se rompa.
     */
    @SuppressWarnings("unchecked")
    private String buscarGooglePlaceId(String nombreLugar) {
        if (!StringUtils.hasText(googlePlacesApiKey) || !StringUtils.hasText(nombreLugar)) {
            return null;
        }
        try {
            log.info("🔍 Buscando Place ID en Google para: '{}'", nombreLugar);

            Map<String, Object> respuesta = placesRestClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .queryParam("query", nombreLugar.trim())
                            .queryParam("key", googlePlacesApiKey)
                            .build())
                    .retrieve()
                    .body(Map.class);

            if (respuesta == null) {
                log.warn("⚠️ Google no encontró resultados para: '{}'", nombreLugar);
                return null;
            }

            List<Map<String, Object>> resultados =
                    (List<Map<String, Object>>) respuesta.get("results");
            if (resultados == null || resultados.isEmpty()) {
                log.warn("⚠️ Google no encontró resultados para: '{}'", nombreLugar);
                return null;
            }

            Object placeId = resultados.get(0).get("place_id");
            log.info("✅ Place ID encontrado en Google: {}", placeId);
            return placeId != null ? placeId.toString() : null;
        } catch (Exception ex) {
            log.error("❌ Error HTTP/Parsing en llamada a Google Places: ", ex);
            return null;
        }
    }

    private String limpiarJson(String texto) {
        String limpio = texto.trim();
        if (limpio.startsWith("```")) {
            limpio = limpio.replaceFirst("^```[a-zA-Z]*\\s*", "");
            if (limpio.endsWith("```")) {
                limpio = limpio.substring(0, limpio.length() - 3);
            }
            limpio = limpio.trim();
        }
        return limpio;
    }

    private boolean esUsuarioDemo() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth.getAuthorities() == null) {
            return false;
        }
        return auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_DEMO".equals(a.getAuthority()));
    }

    private synchronized void verificarLimiteDemo(
            AtomicInteger contador, int limite, String mensajeLimite) {
        if (!esUsuarioDemo()) {
            return;
        }
        LocalDate hoy = LocalDate.now();
        if (!hoy.equals(fechaContadorDemo)) {
            fechaContadorDemo = hoy;
            contadorDemoGemini.set(0);
            contadorDemoGuardarIa.set(0);
            contadorDemoTraduccion.set(0);
        }
        if (contador.incrementAndGet() > limite) {
            throw new IaException(mensajeLimite);
        }
    }
}
