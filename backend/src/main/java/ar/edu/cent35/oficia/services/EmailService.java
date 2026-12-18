package ar.edu.cent35.oficia.services;

import ar.edu.cent35.oficia.configurations.ApiExceptionHandler.ServicioExternoException;
import ar.edu.cent35.oficia.models.Curso;
import ar.edu.cent35.oficia.models.Evaluacion;
import ar.edu.cent35.oficia.models.Persona;
import ar.edu.cent35.oficia.models.ResultadoRuta;
import ar.edu.cent35.oficia.repositories.PersonaRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.text.Normalizer;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import javax.mail.internet.MimeMessage;
import javax.persistence.EntityManager;
import javax.persistence.PersistenceContext;

/**
 * Correo: reportes de ruta, recuperación de clave, códigos de registro y avisos de cursos nuevos (sólo con consentimiento).
 * Se envía por SMTP, o por la API HTTPS de Brevo si hay BREVO_API_KEY (hostings como Railway bloquean el SMTP saliente).
 */
@Service
public class EmailService {
    private static final Logger LOG = LoggerFactory.getLogger(EmailService.class);
    @PersistenceContext
    private EntityManager entityManager;
    private final JavaMailSender mailSender;
    private final PersonaRepository personas;
    private final String host;
    private final String username;
    private final String password;
    private final String from;
    private final String fromName;
    private final String brevoApiKey;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final ObjectMapper json = new ObjectMapper();

    public EmailService(JavaMailSender mailSender, PersonaRepository personas,
                        @Value("${spring.mail.host:}") String host,
                        @Value("${spring.mail.username:}") String username,
                        @Value("${spring.mail.password:}") String password,
                        @Value("${oficia.mail.from:}") String from,
                        @Value("${oficia.mail.from-name:OficIA}") String fromName,
                        @Value("${BREVO_API_KEY:}") String brevoApiKey) {
        this.mailSender = mailSender;
        this.personas = personas;
        this.host = host == null ? "" : host.trim();
        this.username = username == null ? "" : username.trim();
        this.password = password == null ? "" : password;
        this.from = from == null ? "" : from.trim();
        this.fromName = fromName == null || fromName.isBlank() ? "OficIA" : fromName.trim();
        this.brevoApiKey = brevoApiKey == null ? "" : brevoApiKey.trim();
    }

    private boolean usaBrevo() {
        return !brevoApiKey.isBlank() && !from.isBlank();
    }

    /** Permite avisar a la interfaz cuando falta SMTP sin intentar una conexión externa. */
    public boolean estaConfigurado() {
        if (usaBrevo()) return true;
        return !host.isBlank() && !username.isBlank() && !password.isBlank() && !from.isBlank();
    }

    /**
     * Envía una ruta guardada. El HTML se arma acá, con datos de la base y todo el
     * texto escapado: el navegador ya no manda HTML propio, así el servidor no puede
     * usarse para enviar contenido arbitrario a cualquier dirección.
     */
    @Transactional(readOnly = true)
    public void enviarRuta(String destinatario, Evaluacion evaluacion) {
        if (!estaConfigurado()) {
            LOG.warn("Correo no configurado: host vacío={}, usuario vacío={}, clave vacía={}, remitente vacío={}",
                    host.isBlank(), username.isBlank(), password.isBlank(), from.isBlank());
            throw new ServicioExternoException("El envío por correo no está configurado; podés guardar la ruta como PDF.");
        }
        // La evaluación llega "suelta" del controlador (sin sesión de base de datos): se vuelve a
        // cargar acá, dentro de esta transacción, para poder leer cursos e instituciones.
        Evaluacion actual = evaluacion;
        if (entityManager != null && evaluacion.getId() != null) {
            Evaluacion recargada = entityManager.find(Evaluacion.class, evaluacion.getId());
            if (recargada != null) actual = recargada;
        }
        enviarHtml(destinatario, "Tu ruta de formación del " + fechaLarga() + " - OficIA",
                textoPlanoRuta(actual), armarHtmlRuta(actual));
    }

    /** Notifica sólo a perfiles que aceptaron recibir novedades y coinciden con el curso. */
    public void enviarAvisoCurso(String destinatario, Curso curso) {
        if (!estaConfigurado()) return;
        String nombre = escapar(curso.getNombre());
        String institucion = escapar(curso.obtenerInstitucion());
        String descripcion = escapar(curso.getDescripcion());
        String html = plantilla("Nueva propuesta de formación", "Un curso que podría interesarte",
                "<p style=\"margin:0 0 16px\">Por tus intereses registrados, este curso podría resultarte relevante:</p>"
                + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" "
                + "style=\"border:1px solid #f1e3dc;border-left:5px solid #ff7a4a;border-radius:10px;background:#fffaf7\">"
                + "<tr><td style=\"padding:16px 18px\"><div style=\"font-size:17px;font-weight:bold;color:#111827\">"
                + nombre + "</div><div style=\"font-size:13px;color:#6b7280;margin:2px 0 10px\">" + institucion
                + "</div><div style=\"font-size:14px;color:#374151\">" + descripcion + "</div></td></tr></table>"
                + (curso.getUrlFuente() == null ? "" : "<div style=\"margin-top:16px\">"
                        + boton(curso.getUrlFuente(), "Consultar la fuente") + "</div>")
                + "<p style=\"margin:18px 0 0;font-size:13px;color:#6b7280\">Confirmá con la institución los "
                + "requisitos y la vigencia antes de inscribirte.</p>");
        enviarHtml(destinatario, "Una formación que podría interesarte - OficIA",
                "Hay una nueva propuesta formativa que podría interesarte: " + curso.getNombre(), html);
    }

    /** El enlace caduca y no contiene la contraseña nueva ni la anterior. */
    public void enviarRecuperacion(String destinatario, String enlace) {
        enviarHtml(destinatario, "Restablecé tu contraseña de OficIA",
                "Abrí este enlace en los próximos 20 minutos: " + enlace,
                plantilla("Recuperá el acceso", "Cambiá tu contraseña de forma segura",
                        "<p style=\"margin:0 0 16px\">Recibimos un pedido para cambiar tu contraseña de OficIA. "
                        + "El enlace vence en 20 minutos y sirve una sola vez.</p>"
                        + boton(enlace, "Elegir una nueva contraseña")
                        + "<p style=\"margin:18px 0 0;font-size:13px;color:#6b7280\">Si no lo solicitaste, "
                        + "ignorá este correo: tu contraseña no cambió.</p>"));
    }

    /** Código de 6 dígitos para confirmar el correo al crear una cuenta; vence a los 15 minutos. */
    public void enviarCodigoVerificacion(String destinatario, String nombre, String codigo) {
        if (!estaConfigurado()) {
            throw new ServicioExternoException("La verificación por correo aún no está configurada.");
        }
        StringBuilder cajas = new StringBuilder("<table role=\"presentation\" align=\"center\" cellpadding=\"0\" cellspacing=\"0\" "
                + "style=\"margin:22px auto\"><tr>");
        for (char digito : codigo.toCharArray()) {
            cajas.append("<td width=\"48\" height=\"60\" align=\"center\" style=\"background:#fbe9e0;border:2px solid #ff9166;"
                    + "border-radius:10px;font-size:30px;font-weight:bold;color:#0f2a40;font-family:'Segoe UI',Arial,sans-serif\">")
                    .append(escapar(String.valueOf(digito))).append("</td><td width=\"8\"></td>");
        }
        cajas.append("</tr></table>");
        String saludo = nombre == null || nombre.isBlank() ? "Hola" : "Hola, " + escapar(nombre.trim());
        String html = plantilla("Verificá tu correo", "Un último paso para crear tu cuenta",
                "<p style=\"margin:0 0 6px;font-size:15px\"><strong>" + saludo + ".</strong> Para terminar de crear tu cuenta "
                + "escribí este código en la página de OficIA:</p>"
                + cajas
                + "<p style=\"margin:0 0 16px;text-align:center;font-size:13px;color:#4a6070\">El código vence en 15 minutos y "
                + "sirve una sola vez.</p>"
                + "<div style=\"margin:0 0 6px;padding:12px 14px;border-radius:12px;background:#fff8e1;border:1px solid #f2cf63;"
                + "font-size:13px;color:#13222d\"><strong>Por tu seguridad,</strong> no compartas este código con nadie. "
                + "Si vos no pediste crear una cuenta en OficIA, ignorá este correo: no se va a crear nada.</div>");
        enviarHtml(destinatario, "Tu código de verificación de OficIA: " + codigo,
                "Tu código de verificación de OficIA es " + codigo + ". Vence en 15 minutos. "
                + "Si no pediste crear una cuenta, ignorá este mensaje.", html);
    }

    /** Arma el cuerpo del correo con el mismo diseño que el PDF: portada, áreas, cursos con afinidad y plan en tarjetas. */
    String armarHtmlRuta(Evaluacion evaluacion) {
        StringBuilder html = new StringBuilder();
        boolean conIA = evaluacion.getMotorGeneracion() == Evaluacion.Motor.GEMINI;
        html.append("<div style=\"margin:0 0 6px;padding:11px 15px;border-radius:10px;font-size:13px;")
                .append(conIA ? "background:#e8f4fa;border:1px solid #b6d6e8;color:#174d6b\">"
                              : "background:#fbe9e0;border:1px solid #f2b79d;color:#7a2a0b\">")
                .append(conIA ? "<strong>Ruta armada por Ofi,</strong> la inteligencia artificial de OficIA, a partir de tus respuestas y del catálogo de cursos de Río Grande."
                              : "<strong>Orientación de respaldo.</strong> En ese momento el sistema de análisis de Ofi no pudo procesar toda la información, así que esta ruta se armó con el catálogo de cursos y reglas simples.")
                .append("</div>");
        if (!evaluacion.getSectores().isEmpty()) {
            html.append(titulo("Áreas sugeridas"));
            for (String sector : evaluacion.getSectores()) {
                html.append("<span style=\"display:inline-block;background:#e3f0f8;color:#174d6b;border-radius:999px;")
                        .append("padding:5px 14px;margin:0 8px 8px 0;font-size:13px;font-weight:bold\">")
                        .append(escapar(sector)).append("</span>");
            }
        }
        List<ResultadoRuta> resultados = evaluacion.getResultados().stream()
                .sorted(Comparator.comparing(r -> r.getOrden() == null ? Integer.MAX_VALUE : r.getOrden()))
                .collect(Collectors.toList());
        html.append(titulo("Cursos sugeridos para vos"));
        if (resultados.isEmpty()) {
            html.append("<p style=\"margin:0\">No hubo cursos con relación suficiente en el catálogo.</p>");
        }
        for (ResultadoRuta resultado : resultados) {
            html.append(tarjetaCurso(resultado));
        }
        html.append(titulo("Tu plan y próximos pasos")).append(planEnTarjetas(evaluacion.getPlanPersonalizado()));
        return plantilla("Tu ruta de formación",
                "Armada por Ofi el " + fechaLarga() + " · Río Grande, Tierra del Fuego", html.toString());
    }

    /** Versión en texto plano del correo: la leen los clientes sin HTML y mejora la entrega. */
    private static String textoPlanoRuta(Evaluacion evaluacion) {
        StringBuilder t = new StringBuilder("OficIA - Tu ruta de formación (").append(fechaLarga()).append(")\n\n");
        evaluacion.getResultados().stream()
                .sorted(Comparator.comparing(r -> r.getOrden() == null ? Integer.MAX_VALUE : r.getOrden()))
                .forEach(r -> t.append("- ").append(r.getCurso().getNombre()).append(" (")
                        .append(r.getCurso().obtenerInstitucion()).append(")\n"));
        return t.append("\nOficIA orienta; no inscribe ni garantiza vacantes. Confirmá fechas, cupos y requisitos con cada institución.")
                .toString();
    }

    private String tarjetaCurso(ResultadoRuta resultado) {
        Curso curso = resultado.getCurso();
        Integer puntaje = puntajeDe(resultado);
        StringBuilder t = new StringBuilder();
        t.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" ")
                .append("style=\"margin:0 0 12px;border:1px solid #d3dde5;border-left:5px solid #bf3f12;border-radius:12px\">")
                .append("<tr><td style=\"padding:14px 16px\">")
                .append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\"><tr>")
                .append("<td valign=\"top\"><div style=\"font-size:16px;font-weight:bold;color:#13222d;line-height:1.3\">")
                .append(escapar(curso.getNombre())).append("</div>")
                .append("<div style=\"font-size:13px;color:#4a6070;margin-top:2px\">")
                .append(escapar(curso.obtenerInstitucion())).append("</div></td>");
        if (puntaje != null) {
            t.append("<td valign=\"top\" align=\"right\" width=\"90\"><div style=\"background:#fbe9e0;color:#7a2a0b;")
                    .append("border-radius:10px;padding:5px 10px;text-align:center;font-weight:bold\">")
                    .append("<div style=\"font-size:10px;letter-spacing:1px\">AFINIDAD</div>")
                    .append("<div style=\"font-size:18px\">").append(puntaje).append("/100</div></div></td>");
        }
        t.append("</tr></table>");
        List<String> motivos = motivos(resultado.getJustificacion());
        if (!motivos.isEmpty()) {
            t.append("<div style=\"font-size:13px;font-weight:bold;color:#13222d;margin:10px 0 3px\">Por qué te lo recomendamos</div>")
                    .append("<ul style=\"margin:0;padding-left:20px;font-size:13px;color:#13222d\">");
            for (String motivo : motivos) {
                t.append("<li style=\"margin:0 0 3px\">").append(escapar(motivo)).append("</li>");
            }
            t.append("</ul>");
        }
        List<String> meta = new java.util.ArrayList<>();
        if (curso.getModalidad() != null) meta.add("Modalidad: " + escapar(textoModalidad(String.valueOf(curso.getModalidad()))));
        if (curso.getHorario() != null && !curso.getHorario().isBlank()) meta.add("Horario: " + escapar(curso.getHorario()));
        if (!meta.isEmpty()) {
            t.append("<div style=\"font-size:12.5px;color:#2d4151;margin-top:8px\">")
                    .append(String.join(" · ", meta)).append("</div>");
        }
        if (curso.getUrlFuente() != null && curso.getUrlFuente().matches("(?i)^https?://.*")) {
            t.append("<div style=\"font-size:13px;margin-top:8px\"><a href=\"").append(escapar(curso.getUrlFuente()))
                    .append("\" style=\"color:#1f6f9a;font-weight:bold\">Ver la fuente del curso →</a></div>");
        }
        return t.append("</td></tr></table>").toString();
    }

    /** La afinidad (0 a 100) se lee sin depender del nombre exacto del getter de ResultadoRuta. */
    private static Integer puntajeDe(ResultadoRuta resultado) {
        for (String nombre : new String[] {"getPuntajeCompatibilidad", "getPuntaje", "getAfinidad", "getScore"}) {
            try {
                Object valor = resultado.getClass().getMethod(nombre).invoke(resultado);
                if (valor instanceof Number) {
                    return (int) Math.max(0, Math.min(100, Math.round(((Number) valor).doubleValue())));
                }
            } catch (ReflectiveOperationException ignorado) {
                // prueba con el siguiente nombre
            }
        }
        return null;
    }

    private static List<String> motivos(String texto) {
        List<String> lista = new java.util.ArrayList<>();
        if (texto == null) return lista;
        for (String parte : texto.split(";|\\r?\\n")) {
            String limpia = parte.trim().replaceAll("[.\\s]+$", "");
            if (!limpia.isEmpty()) lista.add(Character.toUpperCase(limpia.charAt(0)) + limpia.substring(1));
        }
        return lista;
    }

    private static String textoModalidad(String valor) {
        String t = valor.replace('_', ' ').trim().toLowerCase(Locale.ROOT);
        return t.isEmpty() ? "" : Character.toUpperCase(t.charAt(0)) + t.substring(1);
    }

    private static String fechaLarga() {
        return java.time.ZonedDateTime.now(java.time.ZoneId.of("America/Argentina/Ushuaia"))
                .format(java.time.format.DateTimeFormatter.ofPattern("d 'de' MMMM 'de' yyyy", new Locale("es", "AR")));
    }

    // ---- Plan en tarjetas (igual que el PDF) ----

    /**
     * Divide el plan (Markdown sencillo) en tarjetas por cada título: el panorama laboral, las opciones,
     * los próximos pasos numerados y el aviso de límites tienen su propio color, como en el PDF.
     */
    static String planEnTarjetas(String plan) {
        if (plan == null || plan.isBlank()) return "<p>Plan no disponible.</p>";
        StringBuilder salida = new StringBuilder();
        StringBuilder intro = new StringBuilder();
        String tituloActual = null;
        List<String> lineas = new java.util.ArrayList<>();
        for (String linea : plan.split("\\r?\\n")) {
            String l = linea.trim();
            if (l.startsWith("#")) {
                if (tituloActual != null) salida.append(tarjetaPlan(tituloActual, lineas));
                tituloActual = l.replaceFirst("^#+\\s*", "").replaceAll("\\*\\*", "").trim();
                lineas = new java.util.ArrayList<>();
            } else if (tituloActual == null) {
                if (!l.isEmpty()) intro.append("<p style=\"margin:0 0 10px;font-size:14px\">").append(negritas(escapar(l))).append("</p>");
            } else {
                lineas.add(l);
            }
        }
        if (tituloActual != null) salida.append(tarjetaPlan(tituloActual, lineas));
        return intro.append(salida).toString();
    }

    private static String tarjetaPlan(String titulo, List<String> lineas) {
        String t = normalizarTitulo(titulo);
        boolean pasos = t.contains("proximos pasos");
        boolean aviso = t.contains("limites") || t.contains("validaciones");
        boolean datos = t.contains("panorama") || t.contains("ipiec");
        String estilo = pasos ? "border:2px solid #bf3f12;background:#fdf4ef"
                : aviso ? "border:1px solid #f2cf63;background:#fff8e1"
                : datos ? "border:1px solid #d3dde5;background:#f1f6f9"
                : "border:1px solid #d3dde5;background:#ffffff";
        StringBuilder h = new StringBuilder();
        h.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"margin:0 0 12px;")
                .append(estilo).append(";border-radius:12px\"><tr><td style=\"padding:14px 16px\">")
                .append("<div style=\"font-size:15px;font-weight:bold;color:#0f2a40;margin:0 0 8px\">")
                .append("<span style=\"display:inline-block;width:8px;height:8px;border-radius:50%;background:#ff9166;")
                .append("margin-right:8px\"></span>").append(negritas(escapar(titulo))).append("</div>");
        int numero = 0;
        for (String l : lineas) {
            if (l.isEmpty()) continue;
            boolean esItem = l.startsWith("- ") || l.startsWith("* ");
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(\\d+)[.)]\\s+(.*)$").matcher(l);
            if (pasos && m.matches()) {
                numero++;
                h.append("<table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\" style=\"margin:0 0 8px\"><tr>")
                        .append("<td valign=\"top\" width=\"34\"><div style=\"width:24px;height:24px;border-radius:12px;background:#bf3f12;")
                        .append("color:#ffffff;font-size:12px;font-weight:bold;text-align:center;line-height:24px\">").append(numero)
                        .append("</div></td><td valign=\"top\" style=\"font-size:13.5px;color:#13222d\">")
                        .append(negritas(escapar(m.group(2)))).append("</td></tr></table>");
            } else if (m.matches()) {
                h.append("<div style=\"font-size:14px;font-weight:bold;color:#13222d;margin:12px 0 4px\">")
                        .append(negritas(escapar(m.group(1) + ". " + m.group(2)))).append("</div>");
            } else if (esItem) {
                h.append("<div style=\"font-size:13.5px;color:#13222d;padding:6px 0;border-bottom:1px dashed #d3dde5\">")
                        .append(negritas(escapar(l.substring(2)))).append("</div>");
            } else {
                h.append("<p style=\"margin:0 0 8px;font-size:13.5px;color:#13222d\">").append(negritas(escapar(l))).append("</p>");
            }
        }
        return h.append("</td></tr></table>").toString();
    }

    private static String normalizarTitulo(String texto) {
        return Normalizer.normalize(texto.toLowerCase(Locale.ROOT), Normalizer.Form.NFD).replaceAll("\\p{M}", "");
    }

    // ---- Piezas visuales del correo (estilos en línea: los clientes de correo ignoran las hojas de estilo) ----

    /** Marco común de todos los correos: portada azul oscura con borde naranja, cuerpo blanco y firma centrada. */
    private static String plantilla(String encabezado, String subtitulo, String cuerpo) {
        return "<div style=\"background:#eef2f5;padding:24px 12px;font-family:'Segoe UI',Arial,Helvetica,sans-serif\">"
                + "<table role=\"presentation\" align=\"center\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" "
                + "style=\"max-width:720px;margin:0 auto\">"
                + "<tr><td bgcolor=\"#0f2a40\" style=\"background:#0f2a40;border-radius:16px;border-bottom:5px solid #ff9166;"
                + "padding:22px 26px\"><table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\"><tr>"
                + "<td valign=\"middle\" style=\"padding-right:16px\"><div style=\"width:46px;height:46px;border-radius:14px;"
                + "background:#2a4660;text-align:center;line-height:46px;font-size:0\">"
                + "<span style=\"display:inline-block;width:11px;height:11px;border-radius:50%;background:#ff9166;margin:0 2px\"></span>"
                + "<span style=\"display:inline-block;width:11px;height:11px;border-radius:50%;background:#ffb08f;margin:0 2px\"></span>"
                + "<span style=\"display:inline-block;width:11px;height:11px;border-radius:50%;background:#79bde6;margin:0 2px\"></span>"
                + "</div></td><td valign=\"middle\"><div style=\"font-size:24px;font-weight:bold;color:#ffffff\">OficIA · "
                + escapar(encabezado) + "</div><div style=\"font-size:13px;color:#d6e2ec;margin-top:4px\">"
                + escapar(subtitulo) + "</div></td></tr></table></td></tr>"
                + "<tr><td style=\"height:14px;line-height:14px;font-size:0\">&nbsp;</td></tr>"
                + "<tr><td style=\"background:#ffffff;border-radius:16px;padding:6px 26px 22px;color:#13222d;"
                + "font-size:14px;line-height:1.55\">" + cuerpo + "</td></tr>"
                + "<tr><td style=\"padding:18px 12px;text-align:center;font-size:11.5px;color:#4a6070;line-height:1.6\">"
                + "<div style=\"border-top:1px solid #d3dde5;padding-top:12px\"><strong>OficIA</strong> · Proyecto educativo · "
                + "CENT 35, Río Grande, Tierra del Fuego<br>OficIA orienta; no inscribe ni garantiza vacantes. "
                + "Confirmá fechas, cupos y requisitos con cada institución.</div></td></tr></table></div>";
    }

    private static String titulo(String texto) {
        return "<div style=\"font-size:17px;font-weight:bold;color:#0f2a40;margin:24px 0 10px;padding-bottom:6px;"
                + "border-bottom:2px solid #ff9166\">" + escapar(texto) + "</div>";
    }

    /** Botón a prueba de clientes de correo (tabla con color de fondo). */
    private static String boton(String url, String texto) {
        return "<table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\"><tr>"
                + "<td bgcolor=\"#bf3f12\" style=\"background:#bf3f12;border-radius:8px\">"
                + "<a href=\"" + escapar(url) + "\" style=\"display:inline-block;padding:10px 20px;color:#ffffff;"
                + "font-size:14px;font-weight:bold;text-decoration:none\">" + escapar(texto) + "</a>"
                + "</td></tr></table>";
    }

    /**
     * Convierte el Markdown sencillo del plan (títulos ##, esItems "- " y **negrita**)
     * a HTML. Primero escapa cada línea, así ningún texto generado puede inyectar etiquetas.
     */
    static String markdownBasico(String texto) {
        if (texto == null || texto.isBlank()) return "<p>Plan no disponible.</p>";
        StringBuilder html = new StringBuilder();
        boolean enLista = false;
        for (String linea : texto.split("\\r?\\n")) {
            String limpia = linea.trim();
            boolean esItem = limpia.startsWith("- ") || limpia.startsWith("* ");
            if (enLista && !esItem) {
                html.append("</ul>");
                enLista = false;
            }
            if (limpia.isEmpty()) continue;
            if (esItem) {
                if (!enLista) {
                    html.append("<ul style=\"margin:6px 0 14px;padding-left:22px\">");
                    enLista = true;
                }
                html.append("<li style=\"margin:0 0 6px;color:#374151\">").append(negritas(escapar(limpia.substring(2)))).append("</li>");
            } else if (limpia.startsWith("#")) {
                html.append("<div style=\"font-size:16px;font-weight:bold;color:#111827;margin:20px 0 6px\">")
                        .append(negritas(escapar(limpia.replaceFirst("^#+\\s*", "")))).append("</div>");
            } else {
                html.append("<p style=\"margin:0 0 10px;color:#374151\">").append(negritas(escapar(limpia))).append("</p>");
            }
        }
        if (enLista) html.append("</ul>");
        return html.toString();
    }

    private static String negritas(String escapado) {
        return escapado.replaceAll("\\*\\*(.+?)\\*\\*", "<strong style=\"color:#111827\">$1</strong>");
    }

    /** Envío por HTTPS (puerto 443) con la API de Brevo; no depende de que el hosting permita SMTP. */
    private void enviarPorBrevo(String destinatario, String asunto, String textoPlano, String html) throws Exception {
        Map<String, Object> cuerpo = new LinkedHashMap<>();
        Map<String, Object> remitente = new LinkedHashMap<>();
        remitente.put("name", fromName);
        remitente.put("email", from);
        cuerpo.put("sender", remitente);
        Map<String, Object> para = new LinkedHashMap<>();
        para.put("email", destinatario);
        cuerpo.put("to", java.util.Collections.singletonList(para));
        cuerpo.put("subject", asunto);
        cuerpo.put("htmlContent", html);
        cuerpo.put("textContent", textoPlano);
        HttpRequest pedido = HttpRequest.newBuilder(URI.create("https://api.brevo.com/v3/smtp/email"))
                .timeout(Duration.ofSeconds(20))
                .header("accept", "application/json")
                .header("content-type", "application/json")
                .header("api-key", brevoApiKey)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(cuerpo)))
                .build();
        HttpResponse<String> respuesta = http.send(pedido, HttpResponse.BodyHandlers.ofString());
        if (respuesta.statusCode() / 100 != 2) {
            throw new IllegalStateException("Brevo respondió " + respuesta.statusCode() + ": " + respuesta.body());
        }
    }

    private void enviarHtml(String destinatario, String asunto, String textoPlano, String html) {
        if (usaBrevo()) {
            try {
                enviarPorBrevo(destinatario, asunto, textoPlano, html);
                return;
            } catch (Exception error) {
                if (error instanceof InterruptedException) Thread.currentThread().interrupt();
                LOG.error("Falló el envío de correo por Brevo: {}", causaRaiz(error), error);
                throw new ServicioExternoException("No se pudo enviar el correo. Revisá la configuración del servicio de correo.", error);
            }
        }
        try {
            MimeMessage mensaje = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(mensaje, true, "UTF-8");
            helper.setTo(destinatario);
            helper.setFrom(from, fromName);
            helper.setReplyTo(from);
            helper.setSubject(asunto);
            helper.setText(textoPlano, html);
            mailSender.send(mensaje);
        } catch (Exception error) {
            // El detalle SMTP queda en el servidor; no se devuelve a la API ni puede filtrar configuración.
            LOG.error("Falló el envío de correo (servidor {}, usuario {}): {}", host, username, causaRaiz(error), error);
            throw new ServicioExternoException("No se pudo enviar el correo. Revisá la configuración SMTP.", error);
        }
    }

    /** Devuelve el mensaje de la causa más profunda, útil para ver el motivo real del SMTP. */
    private static String causaRaiz(Throwable error) {
        Throwable actual = error;
        while (actual.getCause() != null && actual.getCause() != actual) actual = actual.getCause();
        return actual.getClass().getSimpleName() + ": " + actual.getMessage();
    }

    private static String escapar(String valor) {
        if (valor == null) return "";
        return valor.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    // ---- Avisos de cursos nuevos ----

    /**
     * Programa el aviso para después del commit: si el alta del curso se revierte no
     * sale ningún correo, y la conexión a la base no queda tomada mientras responde SMTP.
     */
    public void notificarAlConfirmar(Curso curso) {
        if (!estaConfigurado()) return;
        // El texto se arma ahora, mientras la entidad todavía está dentro de la transacción.
        String contenidoCurso = normalizar(String.join(" ",
                valor(curso.getNombre()), valor(curso.getDescripcion()), valor(curso.getRubro()),
                valor(curso.getTipo())));
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    enviarAvisos(curso, contenidoCurso);
                }
            });
        } else {
            enviarAvisos(curso, contenidoCurso);
        }
    }

    /** Un fallo de correo no debe revertir una operación de catálogo ya confirmada. */
    private void enviarAvisos(Curso curso, String contenidoCurso) {
        List<Persona> suscriptores = personas.findByActivoTrueAndRecibirNotificacionesTrue();
        for (Persona persona : suscriptores) {
            if (!coincide(persona, contenidoCurso)) continue;
            try {
                enviarAvisoCurso(persona.getEmail(), curso);
            } catch (RuntimeException ignored) {
                // Se sigue con el resto de los destinatarios.
            }
        }
    }

    private boolean coincide(Persona persona, String curso) {
        String intereses = normalizar(valor(persona.getSectorPrevio()) + " "
                + valor(persona.getIntereses()) + " "
                + String.join(" ", persona.getHabilidades()));
        if (intereses.isBlank() || curso.isBlank()) return false;
        for (String palabra : intereses.split(" ")) {
            if (palabra.length() >= 4 && curso.contains(palabra)) return true;
        }
        return false;
    }

    private String normalizar(String entrada) {
        return Normalizer.normalize(entrada, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9 ]", " ")
                .replaceAll("\\s+", " ").trim();
    }

    private String valor(String texto) {
        return texto == null ? "" : texto.trim();
    }
}
