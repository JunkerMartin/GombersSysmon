package de.gombers.sysmon.common;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.Writer;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import javax.xml.transform.Source;
import javax.xml.transform.stream.StreamSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.xml.bind.JAXBContext;
import jakarta.xml.bind.JAXBElement;
import jakarta.xml.bind.JAXBException;
import jakarta.xml.bind.Marshaller;

/**
 * Ein Marshaller für alle JAXB-Typen. Thread-sicher.
 */
public final class UniversalMarshaller {

    private static final Logger LOGGER = LoggerFactory.getLogger(UniversalMarshaller.class);

    /** Wird beim ersten Zugriff auf die Klasse genau einmal angelegt – thread-sicher ohne synchronized. */
    private static final UniversalMarshaller INSTANCE = new UniversalMarshaller();

    private final Map<Class<?>, JAXBContext> contexts = new ConcurrentHashMap<>();
    private final Map<Class<?>, FactoryCall> factoryCalls = new ConcurrentHashMap<>();

    private record FactoryCall(Object factory, Method method) {
        JAXBElement<?> wrap(Object value) {
            try {
                return (JAXBElement<?>) method.invoke(factory, value);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("ObjectFactory-Aufruf fehlgeschlagen: " + method, e);
            }
        }
    }

    private UniversalMarshaller() {
    }

    public static UniversalMarshaller getInstance() {
        return INSTANCE;
    }

    // ---------------------------------------------------------------- Lesen

    public <T> Optional<T> unmarshal(File xmlFile, Class<T> type) {
        try {
            return Optional.of(unmarshal(new StreamSource(xmlFile), type));
        } catch (JAXBException | RuntimeException e) {
            LOGGER.error("Fehler beim Unmarshalling von {} als {}", xmlFile.getAbsolutePath(), type.getSimpleName(), e);
            return Optional.empty();
        }
    }

    /** Liest XML aus einem String, z. B. die Antwort eines HTTP-Aufrufs. */
    public <T> T unmarshal(String xml, Class<T> type) throws JAXBException {
        return unmarshal(new StringReader(xml), type);
    }

    public <T> T unmarshal(Reader reader, Class<T> type) throws JAXBException {
        return unmarshal(new StreamSource(reader), type);
    }

    public <T> T unmarshal(Source source, Class<T> type) throws JAXBException {
        // funktioniert mit und ohne @XmlRootElement
        return context(type).createUnmarshaller().unmarshal(source, type).getValue();
    }

    // ------------------------------------------------------------ Schreiben

    /** XML als Fragment (ohne XML-Deklaration), bei Fehler null. */
    public String marshal(Object object) {
        try {
            StringWriter sw = new StringWriter();
            marshal(object, sw, false, true);
            return sw.toString();
        } catch (JAXBException | RuntimeException e) {
            LOGGER.error("Fehler beim Marshalling von {}", object == null ? "null" : object.getClass().getSimpleName(), e);
            return null;
        }
    }

    /** Formatiert, UTF-8, mit XML-Deklaration. */
    public void marshal(Object object, File file) throws JAXBException, IOException {
        try (Writer writer = Files.newBufferedWriter(file.toPath(), StandardCharsets.UTF_8)) {
            marshal(object, writer, true, false);
        }
    }

    public void marshal(Object object, Writer writer, boolean formatted, boolean fragment) throws JAXBException {
        Class<?> type = valueType(object);
        Marshaller m = context(type).createMarshaller();
        m.setProperty(Marshaller.JAXB_ENCODING, StandardCharsets.UTF_8.name());
        m.setProperty(Marshaller.JAXB_FORMATTED_OUTPUT, formatted);
        m.setProperty(Marshaller.JAXB_FRAGMENT, fragment);
        m.marshal(asElement(object, type), writer);
    }

    // ---------------------------------------------------------------- Intern

    private JAXBContext context(Class<?> type) {
        return contexts.computeIfAbsent(type, t -> {
            try {
                return JAXBContext.newInstance(t);
            } catch (JAXBException e) {
                throw new IllegalStateException("JAXBContext für " + t.getName() + " nicht erzeugbar", e);
            }
        });
    }

    private static Class<?> valueType(Object object) {
        if (object == null) {
            throw new IllegalArgumentException("Objekt darf nicht null sein");
        }
        return object instanceof JAXBElement<?> e ? e.getDeclaredType() : object.getClass();
    }

    /** Liefert ein marshallbares Root-Element: das Objekt selbst oder per ObjectFactory verpackt. */
    private Object asElement(Object object, Class<?> type) {
        if (object instanceof JAXBElement<?> || context(type).createJAXBIntrospector().isElement(object)) {
            return object;
        }
        return factoryCalls.computeIfAbsent(type, UniversalMarshaller::findFactoryCall).wrap(object);
    }

    private static FactoryCall findFactoryCall(Class<?> type) {
        String factoryName = type.getPackageName() + ".ObjectFactory";
        try {
            Class<?> factoryClass = Class.forName(factoryName, true, type.getClassLoader());
            List<Method> candidates = Arrays.stream(factoryClass.getMethods())
                    .filter(m -> JAXBElement.class.equals(m.getReturnType()))
                    .filter(m -> m.getParameterCount() == 1 && m.getParameterTypes()[0].equals(type))
                    .toList();
            if (candidates.size() != 1) {
                throw new IllegalStateException(candidates.size() + " passende create-Methoden in " + factoryName
                        + " für " + type.getSimpleName() + " – bitte selbst als JAXBElement übergeben");
            }
            return new FactoryCall(factoryClass.getDeclaredConstructor().newInstance(), candidates.get(0));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(type.getName() + " hat kein @XmlRootElement und keine nutzbare " + factoryName, e);
        }
    }
}
