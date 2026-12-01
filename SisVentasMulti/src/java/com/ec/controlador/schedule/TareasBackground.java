/*
 * To change this license header, choose License Headers in Project Properties.
 * To change this template file, choose Tools | Templates
 * and open the template in the editor.
 */
package com.ec.controlador.schedule;

import com.ec.entidad.Factura;
import com.ec.entidad.Tipoambiente;
import com.ec.servicio.HelperPersistencia;
import com.ec.servicio.ServicioFactura;
import com.ec.servicio.ServicioTipoAmbiente;
import com.ec.untilitario.ArchivoUtils;
import com.ec.untilitario.AutorizarDocumentos;
import com.ec.untilitario.XAdESBESSignature;
import ec.gob.sri.comprobantes.util.reportes.ReporteUtil;
import ec.gob.sri.comprobantes.ws.RespuestaSolicitud;
import ec.gob.sri.comprobantes.ws.aut.Autorizacion;
import ec.gob.sri.comprobantes.ws.aut.RespuestaComprobante;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.KeyStore;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Calendar;
import java.util.Date;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.servlet.ServletContextEvent;
import javax.servlet.ServletContextListener;
import javax.servlet.annotation.WebListener;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.naming.NamingException;
import javax.persistence.EntityManager;
import net.sf.jasperreports.engine.JRException;
import net.sf.jasperreports.engine.JasperExportManager;
import net.sf.jasperreports.engine.JasperFillManager;
import net.sf.jasperreports.engine.JasperPrint;

/**
 *
 * @author Darwin
 */
@WebListener
public class TareasBackground implements ServletContextListener {

    private static final Logger LOG = Logger.getLogger(TareasBackground.class.getName());
    private static final int MAX_FACTURAS_POR_CICLO = 8;
    private static final long DELAY_ENTRE_CICLOS_SEG = 5 * 60;
    private ScheduledExecutorService scheduler;
    private final AtomicBoolean cicloEnCurso = new AtomicBoolean(false);

    ServicioTipoAmbiente servicioTipoAmbiente;
    ServicioFactura servicioFactura;
    Tipoambiente amb = new Tipoambiente();
    private static String PATH_BASE = "";

    @Override
    public void contextInitialized(ServletContextEvent sce) {
        LOG.info("Aplicación iniciada. Scheduler SRI cada " + DELAY_ENTRE_CICLOS_SEG + "s, máx "
                + MAX_FACTURAS_POR_CICLO + " por ciclo.");
        try {
            servicioTipoAmbiente = new ServicioTipoAmbiente();
            servicioFactura = new ServicioFactura();
        } catch (Throwable t) {
            LOG.log(Level.SEVERE, "No se pudieron crear servicios del scheduler SRI", t);
        }
        try {
            asegurarColumnaEnvioActivado();
        } catch (Throwable t) {
            LOG.log(Level.WARNING, "No se pudieron crear columnas de cobro/SRI", t);
        }

        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "tareas-background-sri");
            t.setDaemon(true);
            t.setUncaughtExceptionHandler((th, ex) ->
                    LOG.log(Level.SEVERE, "Excepción no capturada en " + th.getName(), ex));
            return t;
        };
        scheduler = Executors.newSingleThreadScheduledExecutor(factory);

        Runnable tarea = () -> {
            if (!cicloEnCurso.compareAndSet(false, true)) {
                LOG.fine("Ciclo SRI anterior aún en curso; se omite esta corrida.");
                return;
            }
            try {
                ejecutarCicloSri();
            } catch (Throwable ex) {
                LOG.log(Level.SEVERE, "Error en ciclo SRI automatico; el scheduler continua", ex);
            } finally {
                cicloEnCurso.set(false);
            }
        };

        scheduler.scheduleWithFixedDelay(tarea, 30, DELAY_ENTRE_CICLOS_SEG, TimeUnit.SECONDS);
    }

    private void ejecutarCicloSri() {
        if (servicioFactura == null) {
            return;
        }
        Calendar cal = Calendar.getInstance();
        cal.add(Calendar.DAY_OF_MONTH, -5);
        Date fechaInicio = ArchivoUtils.recuperarFecha(cal.getTime(), "inicio");
        Date fechaFin = ArchivoUtils.recuperarFecha(new Date(), "fin");
        List<Factura> pendientes = limitar(
                servicioFactura.findBetweenPendientesEnviarSRI(fechaInicio, fechaFin, MAX_FACTURAS_POR_CICLO),
                MAX_FACTURAS_POR_CICLO);
        int cupo = MAX_FACTURAS_POR_CICLO - pendientes.size();
        List<Factura> reenviar = cupo <= 0
                ? Collections.<Factura>emptyList()
                : limitar(servicioFactura.findBetweenDevueltaPorReenviarSRI(fechaInicio, fechaFin, cupo), cupo);
        if (pendientes.isEmpty() && reenviar.isEmpty()) {
            return;
        }
        LOG.info("SRI automatico: grupo de " + (pendientes.size() + reenviar.size())
                + " (máx " + MAX_FACTURAS_POR_CICLO + ") cada " + (DELAY_ENTRE_CICLOS_SEG / 60)
                + " min. Pendientes=" + pendientes.size() + " reenvio=" + reenviar.size());
        Set<Integer> firmaOk = new HashSet<Integer>();
        Set<Integer> firmaFail = new HashSet<Integer>();
        procesarLote(pendientes, firmaOk, firmaFail, false);
        procesarLote(reenviar, firmaOk, firmaFail, true);
    }

    private void procesarLote(List<Factura> lista, Set<Integer> firmaOk, Set<Integer> firmaFail, boolean reenvio) {
        for (Factura items : lista) {
            try {
                amb = items != null ? items.getCod_tipoambiente() : null;
                if (!envioActivadoPara(amb) || AutorizarDocumentos.yaAutorizada(items)) {
                    continue;
                }
                Integer idAmb = amb.getCodTipoambiente();
                if (idAmb == null || firmaFail.contains(idAmb)) {
                    continue;
                }
                if (!firmaOk.contains(idAmb)) {
                    if (!firmaValida(amb)) {
                        firmaFail.add(idAmb);
                        continue;
                    }
                    firmaOk.add(idAmb);
                }
                PATH_BASE = amb.getAmDirBaseArchivos() != null ? amb.getAmDirBaseArchivos() : "";
                if (reenvio) {
                    reenviarSRI(items, amb);
                } else {
                    autorizarFacturasSRI(items, amb);
                }
            } catch (Throwable ex) {
                LOG.log(Level.SEVERE, "Error SRI automatico factura "
                        + (items != null ? items.getFacNumeroText() : "") + "; el ciclo continua", ex);
            }
        }
    }

    private List<Factura> limitar(List<Factura> lista, int max) {
        if (lista == null || lista.isEmpty()) {
            return Collections.emptyList();
        }
        int tope = max > 0 ? max : MAX_FACTURAS_POR_CICLO;
        if (lista.size() <= tope) {
            return new ArrayList<Factura>(lista);
        }
        return new ArrayList<Factura>(lista.subList(0, tope));
    }

    @Override
    public void contextDestroyed(ServletContextEvent sce) {
        System.out.println("Aplicación detenida. Deteniendo scheduler...");
        if (scheduler != null && !scheduler.isShutdown()) {
            scheduler.shutdown();
            try {
                if (scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                    System.out.println("Scheduler detenido correctamente.");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private boolean envioActivadoPara(Tipoambiente ambiente) {
        if (ambiente == null) {
            return false;
        }
        if (!Boolean.TRUE.equals(ambiente.getAmEnvioActivado())) {
            LOG.info("SRI automatico BLOQUEADO. am_envio_activado="
                    + ambiente.getAmEnvioActivado() + " (" + ambiente.getAmRazonSocial() + ")");
            return false;
        }
        return true;
    }

    private boolean firmaValida(Tipoambiente ambiente) {
        FileInputStream fis = null;
        try {
            String rutaFirma = ambiente.getAmDirBaseArchivos() + File.separator
                    + ambiente.getAmFolderFirma() + File.separator + ambiente.getAmDirFirma();
            String contrasena = ambiente.getAmClaveAccesoSri();
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            fis = new FileInputStream(rutaFirma);
            keyStore.load(fis, contrasena.toCharArray());
            return true;
        } catch (Exception e) {
            LOG.log(Level.WARNING, "LA CLAVE DE LA FIRMA ELECTRONICA ES INCORRECTA...!!", e);
            return false;
        } finally {
            if (fis != null) {
                try {
                    fis.close();
                } catch (IOException e) {
                    LOG.log(Level.FINE, "cierre firma", e);
                }
            }
        }
    }

    private void asegurarColumnaEnvioActivado() {
        EntityManager em = HelperPersistencia.getEMF();
        try {
            em.getTransaction().begin();
            try {
                em.createNativeQuery(
                        "ALTER TABLE tipoambiente ADD COLUMN am_envio_activado boolean DEFAULT false")
                        .executeUpdate();
            } catch (Exception e) {
                LOG.log(Level.FINE, "am_envio_activado", e);
            }
            try {
                em.createNativeQuery(
                        "ALTER TABLE tipoambiente ADD COLUMN am_ruc_proveedor character varying(20)")
                        .executeUpdate();
            } catch (Exception e) {
                LOG.log(Level.FINE, "am_ruc_proveedor", e);
            }
            try {
                em.createNativeQuery(
                        "ALTER TABLE tipoambiente ADD COLUMN activar_certificado boolean DEFAULT false")
                        .executeUpdate();
            } catch (Exception e) {
                LOG.log(Level.FINE, "activar_certificado", e);
            }
            try {
                em.createNativeQuery(
                        "ALTER TABLE tipoambiente ADD COLUMN am_entidad_financiera character varying(120)")
                        .executeUpdate();
            } catch (Exception e) {
                LOG.log(Level.FINE, "am_entidad_financiera", e);
            }
            try {
                em.createNativeQuery(
                        "ALTER TABLE factura ADD COLUMN num_comprobante character varying(60)")
                        .executeUpdate();
            } catch (Exception e) {
                LOG.log(Level.FINE, "num_comprobante", e);
            }
            try {
                em.createNativeQuery(
                        "ALTER TABLE factura ADD COLUMN entidad_financiera character varying(120)")
                        .executeUpdate();
            } catch (Exception e) {
                LOG.log(Level.FINE, "entidad_financiera", e);
            }
            try {
                em.createNativeQuery(
                        "ALTER TABLE factura ADD COLUMN valor_comprobante numeric(12,2) DEFAULT 0")
                        .executeUpdate();
            } catch (Exception e) {
                LOG.log(Level.FINE, "valor_comprobante", e);
            }
            try {
                em.createNativeQuery(
                        "ALTER TABLE factura ADD COLUMN valor_efectivo numeric(12,2) DEFAULT 0")
                        .executeUpdate();
            } catch (Exception e) {
                LOG.log(Level.FINE, "valor_efectivo", e);
            }
            em.getTransaction().commit();
        } catch (Exception e) {
            if (em.getTransaction().isActive()) {
                em.getTransaction().rollback();
            }
            LOG.log(Level.WARNING, "No se pudo asegurar am_envio_activado", e);
        } finally {
            if (em != null) {
                em.close();
            }
        }
    }

    private void autorizarFacturasSRI(Factura valor, Tipoambiente ambiente) throws JRException, IOException, NamingException, SQLException, ClassNotFoundException, InstantiationException, IllegalAccessException {
        if (AutorizarDocumentos.yaAutorizada(valor)) {
            return;
        }
        String folderGenerados = PATH_BASE + File.separator + ambiente.getAmGenerados()
                + File.separator + new Date().getYear()
                + File.separator + new Date().getMonth();
        String folderEnviarCliente = PATH_BASE + File.separator + ambiente.getAmEnviocliente()
                + File.separator + new Date().getYear()
                + File.separator + new Date().getMonth();
        String folderFirmado = PATH_BASE + File.separator + ambiente.getAmFirmados()
                + File.separator + new Date().getYear()
                + File.separator + new Date().getMonth();

        String foldervoAutorizado = PATH_BASE + File.separator + ambiente.getAmAutorizados()
                + File.separator + new Date().getYear()
                + File.separator + new Date().getMonth();

        String folderNoAutorizados = PATH_BASE + File.separator + ambiente.getAmNoAutorizados()
                + File.separator + new Date().getYear()
                + File.separator + new Date().getMonth();

        /*EN EL CASO DE NO EXISTIR LOS DIRECTORIOS LOS CREA*/
        File folderGen = new File(folderGenerados);
        if (!folderGen.exists()) {
            folderGen.mkdirs();
        }
        File folderFirm = new File(folderFirmado);
        if (!folderFirm.exists()) {
            folderFirm.mkdirs();
        }

        File folderAu = new File(foldervoAutorizado);
        if (!folderAu.exists()) {
            folderAu.mkdirs();
        }

        File folderCliente = new File(folderEnviarCliente);
        if (!folderCliente.exists()) {
            folderCliente.mkdirs();
        }
        File folderNoAut = new File(folderNoAutorizados);
        if (!folderNoAut.exists()) {
            folderNoAut.mkdirs();
        }
        /*Ubicacion del archivo firmado para obtener la informacion*/

 /*PARA CREAR EL ARCHIVO XML FIRMADO*/
        String nombreArchivoXML = File.separator + "FACT-"
                + valor.getCodestablecimiento()
                + valor.getPuntoemision()
                + valor.getFacNumeroText() + ".xml";


        /*RUTAS FINALES DE,LOS ARCHIVOS XML FIRMADOS Y AUTORIZADOS*/
        String pathArchivoFirmado = folderFirmado + nombreArchivoXML;
        String pathArchivoAutorizado = foldervoAutorizado + nombreArchivoXML;
        String pathArchivoNoAutorizado = folderNoAutorizados + nombreArchivoXML;
        String archivoEnvioCliente = "";

        File f = null;
        File fEnvio = null;
        byte[] datos = null;
        //tipoambiente tiene los parameteos para los directorios y la firma digital
        AutorizarDocumentos aut = new AutorizarDocumentos();
        /*Generamos el archivo XML de la factura*/
        String archivo = aut.generaXMLFactura(valor, ambiente, folderGenerados, nombreArchivoXML, Boolean.FALSE, new Date());

        /*amb.getAmClaveAccesoSri() es el la clave proporcionada por el SRI
        archivo es la ruta del archivo xml generado
        nomre del archivo a firmar*/
        try {
            XAdESBESSignature.firmar(archivo, nombreArchivoXML,
                    ambiente.getAmClaveAccesoSri(), ambiente, folderFirmado);
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Firma electrónica inválida al autorizar " + valor.getFacNumeroText(), e);
            return;
        }

        f = new File(pathArchivoFirmado);

        datos = ArchivoUtils.ConvertirBytes(pathArchivoFirmado);
        //obtener la clave de acceso desde el archivo xml
        String claveAccesoComprobante = ArchivoUtils.obtenerValorXML(f, "/*/infoTributaria/claveAcceso");
        /*GUARDAMOS LA CLAVE DE ACCESO ANTES DE ENVIAR A AUTORIZAR*/
        valor.setFacClaveAcceso(claveAccesoComprobante);
        AutorizarDocumentos autorizarDocumentos = new AutorizarDocumentos();
        RespuestaSolicitud resSolicitud = autorizarDocumentos.validarConReintento(datos, ambiente);
        if (resSolicitud != null && resSolicitud.getComprobantes() != null) {
            // Autorizacion autorizacion = null;

            if ("RECIBIDA".equals(resSolicitud.getEstado())) {
//                try {
//                    Thread.sleep(1000);
//                } catch (InterruptedException ex) {
//                    Logger.getLogger(Tipoambiente.class.getName()).log(Level.SEVERE, null, ex);
//                }
                try {

                    RespuestaComprobante resComprobante = autorizarDocumentos.autorizarConReintento(claveAccesoComprobante, ambiente);
                    if (!AutorizarDocumentos.tieneAutorizaciones(resComprobante)) {
                        valor.setMensajesri("ERROR EN EL METODO DE AUTORIZAR NO DEVUELVE NADA ENVIO");
                        servicioFactura.modificar(valor);
                        return;
                    }

                    for (Autorizacion autorizacion : resComprobante.getAutorizaciones().getAutorizacion()) {
                        FileOutputStream nuevo = null;

                        /*CREA EL ARCHIVO XML AUTORIZADO*/
//                        System.out.println("pathArchivoNoAutorizado " + pathArchivoNoAutorizado);
                        nuevo = new FileOutputStream(pathArchivoNoAutorizado);
                        if (autorizacion.getComprobante() != null) {
                            nuevo.write(autorizacion.getComprobante().getBytes());
                        }

                        if (!"AUTORIZADO".equals(autorizacion.getEstado())) {
                            String texto = AutorizarDocumentos.mensajeAutorizacion(autorizacion);
                            String smsInfo = AutorizarDocumentos.infoAdicionalAutorizacion(autorizacion);
                            if (smsInfo != null && !smsInfo.isEmpty()) {
                                nuevo.write(smsInfo.getBytes());
                            }
                            valor.setMensajesri(texto);
                            valor.setEstadosri(autorizacion.getEstado());
                            valor.setFacMsmInfoSri(smsInfo);
                            nuevo.flush();
                            servicioFactura.modificar(valor);
                        } else {

                            valor.setFacClaveAutorizacion(claveAccesoComprobante);
                            valor.setEstadosri(autorizacion.getEstado());
                            Date fechaAut = new Date();
                            if (autorizacion.getFechaAutorizacion() != null) {
                                Instant instant = autorizacion.getFechaAutorizacion().toGregorianCalendar().toZonedDateTime().toInstant();
                                fechaAut = Date.from(instant);
                                valor.setFacFechaAutorizacion(fechaAut);
                            }
                            archivoEnvioCliente = aut.generaXMLFactura(valor, ambiente, foldervoAutorizado, nombreArchivoXML, Boolean.TRUE, fechaAut);
//                            XAdESBESSignature.firmar(archivoEnvioCliente,
//                                    nombreArchivoXML,
//                                    amb.getAmClaveAccesoSri(),
//                                    amb, foldervoAutorizado);
                            valor.setFacpath(archivoEnvioCliente.replace(".xml", ".pdf"));
                            servicioFactura.modificar(valor);
                            fEnvio = new File(archivoEnvioCliente);

//                            System.out.println("PATH DEL ARCHIVO PARA ENVIAR AL CLIENTE " + archivoEnvioCliente);
//                            reporteGeneralPdfMail(archivoEnvioCliente.replace(".xml", ".pdf"), valor.getFacNumero(), "FACT");
//
//                            String[] attachFiles = new String[2];
//                            attachFiles[0] = archivoEnvioCliente.replace(".xml", ".pdf");
//                            attachFiles[1] = archivoEnvioCliente.replace(".xml", ".xml");
//                            MailerClass mail = new MailerClass();
//                            if (valor.getIdCliente().getCliCorreo() != null) {
//                                mail.sendMailSimple(valor.getIdCliente().getCliCorreo(),
//                                        attachFiles,
//                                        "FACTURA ELECTRONICA",
//                                        valor.getFacClaveAcceso(),
//                                        valor.getFacNumeroText(),
//                                        valor.getFacTotal(),
//                                        valor.getIdCliente().getCliNombre());
//                            }
                        }

                    }
                } catch (Throwable ex) {
                    LOG.log(Level.SEVERE, "autorizarFacturasSRI " + valor.getFacNumeroText(), ex);
                }
            } else {
                String smsInfo = AutorizarDocumentos.mensajesRecepcion(resSolicitud);
                ArchivoUtils.FileCopy(pathArchivoFirmado, pathArchivoNoAutorizado);
                valor.setEstadosri(resSolicitud.getEstado());
                valor.setMensajesri(smsInfo);
                valor.setFacMsmInfoSri(smsInfo);
                if (smsInfo != null) {
//                    if (smsInfo.equals("ERROR SECUENCIAL REGISTRADO")) {
//
//                        if (Messagebox.show("¿El numero de factura ya se encuentra en el SRI desea crear un nuevo secuencial?", "Atención", Messagebox.YES | Messagebox.NO, Messagebox.INFORMATION) == Messagebox.YES) {
//                            numeroFactura();
//                            valor.setFacNumero(numeroFactura);
//                            valor.setFacNumeroText(numeroFacturaText);
//                            Clients.showNotification("EL NUEVO SECUENCIAL ASIGNADO ES:  " + numeroFacturaText + " ESTE DOCUMENTO DEBE SER ENVIADO NUEVAMENTE",
//                                    Clients.NOTIFICATION_TYPE_ERROR, null, "middle_center", 5000, true);
//
//                        }
//
                    servicioFactura.modificar(valor);
//                    }
                }

            }
        } else {

            valor.setMensajesri(resSolicitud != null && resSolicitud.getEstado() != null
                    ? resSolicitud.getEstado() : "SIN MENSAJE DE ERROR AL VALIDAR");
            servicioFactura.modificar(valor);
        }
    }

    private void reenviarSRI(Factura valor, Tipoambiente ambiente)
            throws JRException, IOException, NamingException, SQLException, ClassNotFoundException, InstantiationException, IllegalAccessException {
        if (AutorizarDocumentos.yaAutorizada(valor)) {
            return;
        }

        String folderGenerados = PATH_BASE + File.separator + ambiente.getAmGenerados()
                + File.separator + new Date().getYear()
                + File.separator + new Date().getMonth();
        String folderEnviarCliente = PATH_BASE + File.separator + ambiente.getAmEnviocliente()
                + File.separator + new Date().getYear()
                + File.separator + new Date().getMonth();
        String folderFirmado = PATH_BASE + File.separator + ambiente.getAmFirmados()
                + File.separator + new Date().getYear()
                + File.separator + new Date().getMonth();

        String foldervoAutorizado = PATH_BASE + File.separator + ambiente.getAmAutorizados()
                + File.separator + new Date().getYear()
                + File.separator + new Date().getMonth();

        String folderNoAutorizados = PATH_BASE + File.separator + ambiente.getAmNoAutorizados()
                + File.separator + new Date().getYear()
                + File.separator + new Date().getMonth();

        /*EN EL CASO DE NO EXISTIR LOS DIRECTORIOS LOS CREA*/
        File folderGen = new File(folderGenerados);
        if (!folderGen.exists()) {
            folderGen.mkdirs();
        }
        File folderFirm = new File(folderFirmado);
        if (!folderFirm.exists()) {
            folderFirm.mkdirs();
        }

        File folderAu = new File(foldervoAutorizado);
        if (!folderAu.exists()) {
            folderAu.mkdirs();
        }

        File folderCliente = new File(folderEnviarCliente);
        if (!folderCliente.exists()) {
            folderCliente.mkdirs();
        }
        File folderNoAut = new File(folderNoAutorizados);
        if (!folderNoAut.exists()) {
            folderNoAut.mkdirs();
        }
        /*Ubicacion del archivo firmado para obtener la informacion*/

 /*PARA CREAR EL ARCHIVO XML FIRMADO*/
        String nombreArchivoXML = File.separator + "FACT-"
                + valor.getCodestablecimiento()
                + valor.getPuntoemision()
                + valor.getFacNumeroText() + ".xml";


        /*RUTAS FINALES DE,LOS ARCHIVOS XML FIRMADOS Y AUTORIZADOS*/
        String pathArchivoFirmado = folderFirmado + nombreArchivoXML;
        String pathArchivoAutorizado = foldervoAutorizado + nombreArchivoXML;
        String pathArchivoNoAutorizado = folderNoAutorizados + nombreArchivoXML;
        String archivoEnvioCliente = "";

        File f = null;
        File fEnvio = null;
        byte[] datos = null;
        //tipoambiente tiene los parameteos para los directorios y la firma digital
        AutorizarDocumentos aut = new AutorizarDocumentos();
        /*Generamos el archivo XML de la factura*/
        String archivo = aut.generaXMLFactura(valor, ambiente, folderGenerados, nombreArchivoXML, Boolean.FALSE, new Date());

        /*amb.getAmClaveAccesoSri() es el la clave proporcionada por el SRI
        archivo es la ruta del archivo xml generado
        nomre del archivo a firmar*/
        try {
            XAdESBESSignature.firmar(archivo, nombreArchivoXML,
                    ambiente.getAmClaveAccesoSri(), ambiente, folderFirmado);
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Firma electrónica inválida al reenviar " + valor.getFacNumeroText(), e);
            return;
        }

        f = new File(pathArchivoFirmado);

        datos = ArchivoUtils.ConvertirBytes(pathArchivoFirmado);
        //obtener la clave de acceso desde el archivo xml
        String claveAccesoComprobante = ArchivoUtils.obtenerValorXML(f, "/*/infoTributaria/claveAcceso");
        /*GUARDAMOS LA CLAVE DE ACCESO ANTES DE ENVIAR A AUTORIZAR*/
        valor.setFacClaveAcceso(claveAccesoComprobante);
        AutorizarDocumentos autorizarDocumentos = new AutorizarDocumentos();
//        RespuestaSolicitud resSolicitud = autorizarDocumentos.validar(datos);
//        if (resSolicitud != null && resSolicitud.getComprobantes() != null) {
//            // Autorizacion autorizacion = null;
//
//            if (resSolicitud.getEstado().equals("RECIBIDA")) {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException ex) {
            Logger.getLogger(Tipoambiente.class.getName()).log(Level.SEVERE, null, ex);
        }
        try {

            RespuestaComprobante resComprobante = autorizarDocumentos.autorizarConReintento(claveAccesoComprobante, ambiente);
            System.out.println("RespuestaComprobante " + resComprobante);
//            if (resComprobante.getAutorizaciones().getAutorizacion() == null) {
//                Clients.showNotification("No se encontro el documento, presione el boton enviar.",
//                        Clients.NOTIFICATION_TYPE_ERROR, null, "middle_center", 5000, true);
//                return;
//            }

            if (!AutorizarDocumentos.tieneAutorizaciones(resComprobante)) {
                valor.setMensajesri("ERROR EN EL METODO DE AUTORIZAR NO DEVUELVE NADA REENVIO");
                servicioFactura.modificar(valor);
                return;
            }
            for (Autorizacion autorizacion : resComprobante.getAutorizaciones().getAutorizacion()) {
                FileOutputStream nuevo = null;

                /*CREA EL ARCHIVO XML AUTORIZADO*/
                if (!"AUTORIZADO".equals(autorizacion.getEstado())) {
//                    System.out.println("pathArchivoNoAutorizado " + pathArchivoNoAutorizado);
//                    nuevo = new FileOutputStream(pathArchivoNoAutorizado);
//                    nuevo.write(autorizacion.getComprobante().getBytes());

                    String texto = AutorizarDocumentos.mensajeAutorizacion(autorizacion);
//                    nuevo.write(autorizacion.getMensajes().getMensaje().get(0).getMensaje().getBytes());
//                    if (autorizacion.getMensajes().getMensaje().get(0).getInformacionAdicional() != null) {
//                        nuevo.write(autorizacion.getMensajes().getMensaje().get(0).getInformacionAdicional().getBytes());
//                    }

                    valor.setMensajesri(texto);
//                    nuevo.flush();
                    System.out.println("ERROR AL ENVIAR AL SRI " + texto);
                } else {

                    valor.setFacClaveAutorizacion(claveAccesoComprobante);
                    valor.setEstadosri(autorizacion.getEstado());
                    Date fechaAut = new Date();
                    if (autorizacion.getFechaAutorizacion() != null) {
                        fechaAut = autorizacion.getFechaAutorizacion().toGregorianCalendar().getTime();
                        valor.setFacFechaAutorizacion(fechaAut);
                    }

                    /*se agrega la la autorizacion, fecha de autorizacion y se firma nuevamente*/
                    archivoEnvioCliente = aut.generaXMLFactura(valor, ambiente, foldervoAutorizado, nombreArchivoXML, Boolean.TRUE, fechaAut);
                    try {
                        XAdESBESSignature.firmar(archivoEnvioCliente,
                                nombreArchivoXML,
                                ambiente.getAmClaveAccesoSri(),
                                ambiente, foldervoAutorizado);
                    } catch (Exception e) {
                        LOG.log(Level.WARNING, "Firma al guardar XML autorizado " + valor.getFacNumeroText(), e);
                    }

                    fEnvio = new File(archivoEnvioCliente);
                }

//                System.out.println("PATH DEL ARCHIVO PARA ENVIAR AL CLIENTE " + archivoEnvioCliente);
//                ArchivoUtils.reporteGeneralPdfMail(archivoEnvioCliente.replace(".xml", ".pdf"), valor.getFacNumero(), "FACT");
//                ArchivoUtils.zipFile(fEnvio, archivoEnvioCliente);
                /*GUARDA EL PATH PDF CREADO*/
                valor.setFacpath(archivoEnvioCliente.replace(".xml", ".pdf"));
                servicioFactura.modificar(valor);
                /*envia el mail*/

//                String[] attachFiles = new String[2];
//                attachFiles[0] = archivoEnvioCliente.replace(".xml", ".pdf");
//                attachFiles[1] = archivoEnvioCliente.replace(".xml", ".xml");
//                MailerClass mail = new MailerClass();
//                if (valor.getIdCliente().getCliCorreo() != null) {
//                    mail.sendMailSimple(valor.getIdCliente().getCliCorreo(),
//                            attachFiles,
//                            "FACTURA ELECTRONICA",
//                            valor.getFacClaveAcceso(),
//                            valor.getFacNumeroText(),
//                            valor.getFacTotal(),
//                            valor.getIdCliente().getCliNombre());
//                }
            }
        } catch (Throwable ex) {
            LOG.log(Level.SEVERE, "Error SRI al reenviar automático " + valor.getFacNumeroText() + "; no se duplica la factura", ex);
        }

    }

    public static void reporteGeneralPdfMail(String pathPDF, Integer numeroFactura, String tipo) throws JRException, IOException, ClassNotFoundException, InstantiationException, IllegalAccessException, SQLException, NamingException {
        EntityManager emf = HelperPersistencia.getEMF();
        Connection con = null;
        try {
            emf.getTransaction().begin();
            con = emf.unwrap(Connection.class);
            String reportPath = ReporteUtil.class.getResource("/reportes/factura.jasper").getPath();
//            String reportPath = "";
//            emf.getTransaction().begin();
//            con = emf.unwrap(Connection.class);
//            if (tipo.contains("FACT")) {
//                reportPath = reportFile + File.separator + "factura.jasper";
//            } else if (tipo.contains("NCRE")) {
//                reportPath = reportFile + File.separator + "notacr.jasper";
//            } else if (tipo.contains("RET")) {
//                reportPath = reportFile + File.separator + "retencion.jasper";
//            } else if (tipo.contains("GUIA")) {
//                reportPath = reportFile + File.separator + "guia.jasper";
//            }

            Map<String, Object> parametros = new HashMap<String, Object>();

            //  parametros.put("codUsuario", String.valueOf(credentialLog.getAdUsuario().getCodigoUsuario()));
            parametros.put("numfactura", numeroFactura);

            if (con != null) {
                System.out.println("Conexión Realizada Correctamenteeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee");
            }
            FileInputStream is = null;
            is = new FileInputStream(reportPath);

//                byte[] buf = JasperRunManager.runReportToPdf(is, parametros, con);
            JasperPrint print = JasperFillManager.fillReport(reportPath, parametros, con);
            JasperExportManager.exportReportToPdfFile(print, pathPDF);
        } catch (FileNotFoundException e) {
            System.out.println("Error en generar el reporte file " + e.getMessage());
        } catch (JRException e) {
            System.out.println("Error en generar el reporte JRE  " + e.getMessage());
        } finally {
            if (con != null) {
                con.close();
            }
            if (emf != null) {
                emf.close();
                System.out.println("cerro entity");
            }
        }

    }
}
