# StAX 1.0.1 resolves factories by the relocated service/property names.
-keep class com.fasterxml.aalto.stax.InputFactoryImpl { public <init>(); }
-keep class com.fasterxml.aalto.stax.OutputFactoryImpl { public <init>(); }
-keep class com.fasterxml.aalto.stax.EventFactoryImpl { public <init>(); }
-keepnames class dev.noema.office.stax.XMLInputFactory
-keepnames class dev.noema.office.stax.XMLOutputFactory
-keepnames class dev.noema.office.stax.XMLEventFactory
-keep class org.apache.poi.schemas.ooxml.system.ooxml.TypeSystemHolder { public static final org.apache.poi.schemas.ooxml.system.ooxml.TypeSystemHolder typeSystem; }
-keep class org.apache.xmlbeans.impl.schema.TypeSystemHolder { public static final org.apache.xmlbeans.impl.schema.TypeSystemHolder typeSystem; }
-keep class org.apache.xmlbeans.metadata.system.sXMLCONFIG.TypeSystemHolder { public static final org.apache.xmlbeans.metadata.system.sXMLCONFIG.TypeSystemHolder typeSystem; }
-keep class org.apache.xmlbeans.metadata.system.sXMLLANG.TypeSystemHolder { public static final org.apache.xmlbeans.metadata.system.sXMLLANG.TypeSystemHolder typeSystem; }
-keep class org.apache.xmlbeans.metadata.system.sXMLSCHEMA.TypeSystemHolder { public static final org.apache.xmlbeans.metadata.system.sXMLSCHEMA.TypeSystemHolder typeSystem; }

# XMLBeans instantiates each of these document wrappers by its schema-derived class name.
-keep class org.openxmlformats.schemas.presentationml.x2006.main.impl.PresentationDocumentImpl { public <init>(org.apache.xmlbeans.SchemaType); }
-keep class org.openxmlformats.schemas.presentationml.x2006.main.impl.SldDocumentImpl { public <init>(org.apache.xmlbeans.SchemaType); }
-keep class org.openxmlformats.schemas.presentationml.x2006.main.impl.SldMasterDocumentImpl { public <init>(org.apache.xmlbeans.SchemaType); }
-keep class org.openxmlformats.schemas.presentationml.x2006.main.impl.SldLayoutDocumentImpl { public <init>(org.apache.xmlbeans.SchemaType); }
-keep class org.openxmlformats.schemas.wordprocessingml.x2006.main.impl.DocumentDocumentImpl { public <init>(org.apache.xmlbeans.SchemaType); }
-keep class org.openxmlformats.schemas.spreadsheetml.x2006.main.impl.WorkbookDocumentImpl { public <init>(org.apache.xmlbeans.SchemaType); }
-keep class org.openxmlformats.schemas.spreadsheetml.x2006.main.impl.WorksheetDocumentImpl { public <init>(org.apache.xmlbeans.SchemaType); }

# Log4j API annotates OSGi and build-time metadata that has no implementation on Android.
-dontwarn aQute.bnd.annotation.baseline.BaselineIgnore
-dontwarn aQute.bnd.annotation.spi.ServiceConsumer
-dontwarn aQute.bnd.annotation.spi.ServiceProvider
-dontwarn edu.umd.cs.findbugs.annotations.Nullable
-dontwarn edu.umd.cs.findbugs.annotations.SuppressFBWarnings
-dontwarn org.jspecify.annotations.NullMarked
-dontwarn org.osgi.framework.Bundle
-dontwarn org.osgi.framework.BundleContext
-dontwarn org.osgi.framework.FrameworkUtil
-dontwarn org.osgi.framework.ServiceReference
-dontwarn org.osgi.framework.wiring.BundleRevision
