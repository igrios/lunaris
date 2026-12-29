# Auditoría de reservas de pasajeros recurrentes

**Lunaris Ansenuza · 28/12/2026 · Java 21, Spring Boot 3.5, JPA, PostgreSQL y frontend administrativo**

Revisión estática del código local. Sin acceso a los registros de producción. Los ejemplos son escenarios propuestos para reproducción. La auditoría no modifica lógica ni aplica migraciones.

## Resumen ejecutivo

El formulario asistido puede combinar datos de un viaje con el UUID de otro del mismo pasajero. Las consultas que eligen los datos y la identidad aplican criterios distintos. El riesgo aumenta con varios viajes elegibles. Por separado, el panel oculta de forma predeterminada las filas cuya fecha de viaje cae fuera del mes actual.

| Incidente | Evidencia | Diagnóstico |
|---|---|---|
| Edición del viaje equivocado | Dos selecciones independientes por teléfono | Riesgo directo en código |
| Duplicación SAN-COR-001 / SAN-COR-003 | UUID vacío deriva en alta | Falta demostrar pérdida de ID o doble envío |
| Enero de 2027 ausente en diciembre | Filtro mensual en la plantilla | Confirmado para filas elegibles |
| Diferencia de importes | Base compartida con aprobación incompleta o cambio posterior de precio | Depende de valores persistidos |
| Tramos invertidos | Principal elegido por fecha, UUID o sufijo | Riesgo directo en código |
| Comprobante asociado a otro viaje | Primer pendiente del pasajero | Riesgo en el bot |

La interfaz administrativa identificada está en Thymeleaf y JavaScript. En el proyecto React/Vite vecino `../Lunaris_web` no se identificó la implementación de estas pantallas. No hay evidencia para atribuir el problema a un hook de React.

## 1. Cinco causas prioritarias

### 1. Datos e identidad procedentes de viajes distintos

**Crítica.** [AssistedChatService.java:54-88](src/main/java/com/lunaris/ansenuza/application/usecase/AssistedChatService.java#L54-L88), método `prefill(String phone)`, recupera el primer viaje manual o especial elegible desde hoy. Excluye cancelados, rechazados, vencidos y ciertos estados operativos finales. [ReservationRepository.java:193-198](src/main/java/com/lunaris/ansenuza/domain/repository/ReservationRepository.java#L193-L198), método `findByPassengerPhone`, ordena el historial así.

```sql
SELECT r FROM Reservation r
WHERE r.passenger.phone = :phone
ORDER BY r.travelDate ASC, r.departureSchedule ASC, r.createdAt DESC
```

Predomina el viaje elegible más próximo. La creación reciente solo desempata fecha y horario.

```java
data.setPickupLocality(trip.getPickupLocality());
data.setDestination(trip.getDestination());
data.setPickupAddress(trip.getPickupAddress());
data.setPassengerCount(trip.getTotalSeats());
data.setTravelDate(trip.getTravelDate());
data.setReturnDate(trip.getReturnDate());
data.setRoundTrip(trip.getRoundTrip());
data.setRequiresInvoice(trip.getRequiresInvoice());
data.setCompanionNames(trip.getCompanionNames());
data.setScheduleBlock(trip.getDepartureSchedule());
```

La sesión sobrescribe campos individualmente. [AssistedReservationDraftService.java:70-90](src/main/java/com/lunaris/ansenuza/application/usecase/AssistedReservationDraftService.java#L70-L90), método `initialForm`, traslada esos datos al formulario y puede sustituir el CUIL de sesión por el del perfil.

[AssistedChatService.java:28-50](src/main/java/com/lunaris/ansenuza/application/usecase/AssistedChatService.java#L28-L50), método `editableGroup`, combina candidatos del teléfono original y normalizado, admite otros orígenes y prioriza el código exacto de sesión. Desempata por fecha, expande el grupo y ordena los tramos por fecha y creación.

```java
.sorted(java.util.Comparator.comparing((Reservation r) -> session != null
        && java.util.Objects.equals(session.getReservationCode(), r.getReservationCode()) ? 0 : 1)
        .thenComparing(Reservation::getTravelDate))
.findFirst().orElse(null);
```

[AssistedReservationDraftService.java:29-47](src/main/java/com/lunaris/ansenuza/application/usecase/AssistedReservationDraftService.java#L29-L47), método `prefill`, une los resultados.

```java
var group = assisted.editableGroup(phone);
if (!group.isEmpty() && form.getReservationId() == null) form.setReservationId(group.getFirst().getId());
```

**Ejemplo.** SAN-COR-001 finalizó el 10/12/2026. SAN-COR-002 es manual y sale el 05/01/2027. SAN-COR-003 sale el 15/01/2027 y su código de tramo está en sesión. Sin borrador ni campos de sesión que corrijan los valores, el formulario puede recibir fecha, domicilio y solicitud de factura de 002 junto con el UUID de 003. Guardarlo puede modificar 003. Un viaje pasado finalizado por sí solo no satisface este selector.

### 2. Borrador por teléfono y creación condicionada por un UUID opcional

**Crítica.** [AssistedReservationDraftService.java:51-67](src/main/java/com/lunaris/ansenuza/application/usecase/AssistedReservationDraftService.java#L51-L67), método `save`, normaliza el teléfono de origen y serializa el formulario.

```java
var draft = drafts.findFirstByPhone(draftPhone).orElseGet(
        com.lunaris.ansenuza.domain.model.AssistedReservationDraft::new);
draft.setPhone(draftPhone);
draft.setContent(payload);
draft.setUpdatedAt(com.lunaris.ansenuza.shared.ArgentinaTime.now());
drafts.saveAndFlush(draft);
```

El borrador se comparte entre operaciones del mismo teléfono. Al recuperarlo, un UUID anterior se conserva. Si falta, se intenta inferir mediante el grupo editable. [ClearAssistedDraftOnReservationCreated.java:20](src/main/java/com/lunaris/ansenuza/application/usecase/ClearAssistedDraftOnReservationCreated.java#L20) elimina por teléfono del pasajero. Verificar que coincida con el teléfono de origen cuando se reserva para terceros.

#### Trazado desde split-view al formulario completo

| Paso | Referencia | Resultado |
|---|---|---|
| 1 | [chat-room.html:119](src/main/resources/templates/admin/chat-room.html#L119) | Campo oculto reservationId |
| 2 | [chat-room.html:292-295](src/main/resources/templates/admin/chat-room.html#L292-L295) | «Guardar y abrir formulario completo» envía el borrador. Confirmar es otra acción |
| 3 | [AssistedReservationDraftController.java:17-29](src/main/java/com/lunaris/ansenuza/infrastructure/web/controller/AssistedReservationDraftController.java#L17-L29), save | POST /reservations/draft y redirección a /reservations/new?chatPhone=… |
| 4 | [ReservationViewController.java:121-150](src/main/java/com/lunaris/ansenuza/infrastructure/web/controller/ReservationViewController.java#L121-L150) | Recupera formulario y, si hay UUID, completa regreso y horario desde el estado |
| 5 | [reservation-form.html:258-272](src/main/resources/templates/reservation-form.html#L258-L272) | Conserva el UUID oculto y dirige el formulario regular a /admin/bot/monitor/cargar-reserva-web |
| 6 | [BotMonitorController.java:292-342](src/main/java/com/lunaris/ansenuza/infrastructure/web/controller/BotMonitorController.java#L292-L342), cargarReservaWebTradicional | Arma la reserva, aplica opciones y ejecuta el caso de uso |
| 7 | [ManualTripWebMapper.java:13](src/main/java/com/lunaris/ansenuza/infrastructure/web/mapper/ManualTripWebMapper.java#L13), applyOptions | `reservation.setId(options.getReservationId());` |
| 8 | [CreateManualReservationUseCase.java:32-44](src/main/java/com/lunaris/ansenuza/application/usecase/CreateManualReservationUseCase.java#L32-L44), execute | Selecciona alta o edición |

```java
return reservation.getId() == null
        ? reservations.saveManualReservationFlow(reservation, returnSchedule)
        : reservations.updateManualReservationFlow(reservation, returnSchedule, permissionSubmitted);
```

[ReservationService.java:87-103](src/main/java/com/lunaris/ansenuza/domain/model/service/ReservationService.java#L87-L103) rechaza UUID presente en el alta. El flujo especial también expone `reservationId: fields.get('reservationId') || null` en [reservation-form.html:975](src/main/resources/templates/reservation-form.html#L975) y envía con fetch en [reservation-form.html:1005](src/main/resources/templates/reservation-form.html#L1005).

**Límite de la evidencia.** Guardar el borrador no inserta una reserva. Ambas plantillas incluyen el ID. La actualización de sugerencias de [chat-room.html:364-375](src/main/resources/templates/admin/chat-room.html#L364-L375) toca domicilio y notas. No se demostró que JavaScript elimine el ID. Un ID viejo puede provocar una edición equivocada. Para explicar dos grupos nuevos hay que verificar UUID ausente, doble POST o reintento. No se identificó idempotencia en este recorrido. El salto de numeración por sí solo no demuestra duplicación.

### 3. Comprobante asignado al primer pendiente del pasajero

**Crítica para pagos.** [ProcessPaymentReceiptUseCase.java:79-89](src/main/java/com/lunaris/ansenuza/application/usecase/ProcessPaymentReceiptUseCase.java#L79-L89) normaliza el teléfono y selecciona entre tres estados.

```java
Optional<Reservation> pendingReservation = reservationRepository
        .findByPassengerOrderByTravelDateAscDepartureScheduleAscCreatedAtDesc(passenger)
        .stream()
        .filter(candidate -> "PENDING_PAYMENT".equals(candidate.getStatus())
                || "PAYMENT_RECEIVED".equals(candidate.getStatus())
                || "PENDING_VERIFICATION".equals(candidate.getStatus()))
        .findFirst();
```

[PersistPaymentReceiptUseCase.java:29-41](src/main/java/com/lunaris/ansenuza/application/usecase/PersistPaymentReceiptUseCase.java#L29-L41), método `execute(String phoneNumber, String receiptUrl)`, busca directamente el teléfono recibido y filtra solo PENDING_PAYMENT. Ambos usan [ReservationRepository.java:311-312](src/main/java/com/lunaris/ansenuza/domain/repository/ReservationRepository.java#L311-L312) sin límite inferior de fecha ni grupo en la selección inicial.

Con A pendiente de diciembre, B de enero y C de febrero, un comprobante destinado a B puede terminar en A. La expansión posterior del grupo partiría de la reserva equivocada. Existen rutas por código en [PersistPaymentReceiptUseCase.java:82-88](src/main/java/com/lunaris/ansenuza/application/usecase/PersistPaymentReceiptUseCase.java#L82-L88) y [PersistPaymentReceiptUseCase.java:111](src/main/java/com/lunaris/ansenuza/application/usecase/PersistPaymentReceiptUseCase.java#L111). Hay que identificar la sobrecarga usada en cada incidente. Este hallazgo del bot no prueba que el formulario manual pase por esos métodos.

### 4. Criterios incompatibles para el tramo principal

**Alta.** El sentido geográfico y la posición dentro del itinerario son conceptos diferentes.

| Componente | Selección |
|---|---|
| [AssistedChatService.java:47-50](src/main/java/com/lunaris/ansenuza/application/usecase/AssistedChatService.java#L47-L50), editableGroup | Primera fecha, luego creación |
| [ReservationService.java:108-119](src/main/java/com/lunaris/ansenuza/domain/model/service/ReservationService.java#L108-L119), updateManualReservationFlow | UUID enviado por el formulario |
| [BookingInvoiceAmount.java:21-29](src/main/java/com/lunaris/ansenuza/domain/model/service/BookingInvoiceAmount.java#L21-L29), primaryReservation | Código base, sufijo -IDA o menor código |
| [UpdateReservationUseCase.java:242-248](src/main/java/com/lunaris/ansenuza/application/usecase/UpdateReservationUseCase.java#L242-L248) | Al inicializar el estado elige código base, -IDA o inferPrimary |

**Creación.** [ReservationService.java:314-318](src/main/java/com/lunaris/ansenuza/domain/model/service/ReservationService.java#L314-L318) conserva el sentido recibido o lo deriva mediante [ReservationService.java:505-515](src/main/java/com/lunaris/ansenuza/domain/model/service/ReservationService.java#L505-L515), `routeDirection`. Si solo el origen es Córdoba, devuelve VUELTA. Si ambos extremos tienen la misma clasificación, usa IDA. [ReservationService.java:394-396](src/main/java/com/lunaris/ansenuza/domain/model/service/ReservationService.java#L394-L396) genera el código principal. [ReservationService.java:429-469](src/main/java/com/lunaris/ansenuza/domain/model/service/ReservationService.java#L429-L469) usa la fecha de regreso para el segundo tramo, contempla regreso abierto, invierte sentido, conserva grupo y asigna el horario de regreso.

**Edición.** [BotMonitorController.java:320-339](src/main/java/com/lunaris/ansenuza/infrastructure/web/controller/BotMonitorController.java#L320-L339) recibe fecha, horario, sentido, tipo y regreso. [ReservationService.java:158-182](src/main/java/com/lunaris/ansenuza/domain/model/service/ReservationService.java#L158-L182) calcula por UUID qué tramo invertir. Estas son las instrucciones relevantes del bloque.

```java
boolean reverse = !leg.getId().equals(primary.getId());
leg.setRouteDirection(reverse ? oppositeDirection(direction) : direction);
leg.setTravelDate(reverse ? input.getReturnDate() : input.getTravelDate());
leg.setReturnDate(input.getReturnDate());
leg.setDepartureSchedule(reverse ? returnSchedule : input.getDepartureSchedule());
```

[ReservationViewController.java:131-139](src/main/java/com/lunaris/ansenuza/infrastructure/web/controller/ReservationViewController.java#L131-L139) puede sobrescribir regreso y horario desde el estado de edición. El panel también modifica fecha y sentido en [UpdateReservationUseCase.java:497-548](src/main/java/com/lunaris/ansenuza/application/usecase/UpdateReservationUseCase.java#L497-L548).

| Código | Recorrido | Fecha | Posición |
|---|---|---|---|
| COR-SAN-001-VUELTA | Córdoba → San Francisco | 05/01 | Salida |
| COR-SAN-001-IDA | San Francisco → Córdoba | 10/01 | Regreso |

Facturación puede mostrar el 10/01. Si el UUID del regreso entra como principal en la edición manual, las fechas y horarios pueden aplicarse a los tramos opuestos. También afecta a pasajeros nuevos. La selección histórica aumenta la exposición.

### 5. Resolución inconsistente del perfil

**Alta.** [CreateManualReservationUseCase.java:32-41](src/main/java/com/lunaris/ansenuza/application/usecase/CreateManualReservationUseCase.java#L32-L41) normaliza el teléfono y actualiza nombre, apellido y CUIL informado en el perfil resultante.

```java
Passenger passenger = passengers.findFirstByPhone(phone).orElseGet(Passenger::new);
```

[CreateReservationUseCase.java:250-275](src/main/java/com/lunaris/ansenuza/application/usecase/CreateReservationUseCase.java#L250-L275), métodos `resolvePassenger` y `resolvePassengerBySubmittedIdentity`, prioriza el UUID recibido. Si no existe, vuelve a buscar por teléfono normalizado. El parámetro `existingPassenger` de [CreateReservationUseCase.java:81-112](src/main/java/com/lunaris/ansenuza/application/usecase/CreateReservationUseCase.java#L81-L112) también cambia validaciones y cálculo de tarifa según la entrada al caso de uso. Encontrar un perfil durante la resolución interna no implica que ese parámetro estuviera presente.

[PassengerDetailsService.java:27-43](src/main/java/com/lunaris/ansenuza/application/usecase/PassengerDetailsService.java#L27-L43), `findByPhone`, intenta primero el valor recortado y después el normalizado. [BotMonitorController.java:197-198](src/main/java/com/lunaris/ansenuza/infrastructure/web/controller/BotMonitorController.java#L197-L198) usa el teléfono recortado. [PassengerRepository.java:14-32](src/main/java/com/lunaris/ansenuza/domain/repository/PassengerRepository.java#L14-L32) contiene findFirstByPhone, findByPhone, findByPhoneForUpdate y findByDocument. Un Optional no garantiza unicidad en la base. El primer resultado sin orden tampoco resuelve ambigüedades.

[PassengerDetailsService.java:46-52](src/main/java/com/lunaris/ansenuza/application/usecase/PassengerDetailsService.java#L46-L52), `findByCuil`, limita a un resultado la búsqueda del documento limpio.

```sql
select p from Passenger p
where replace(replace(replace(trim(p.cuil), '-', ''), '.', ''), ' ', '') = :document
order by p.id
```

La consulta elimina separadores. No equipara automáticamente un DNI de ocho dígitos con su CUIL completo. El autocompletado puede encontrar un perfil histórico que el alta no recupere con la representación normalizada. Verificar variantes locales, 549 y +549, teléfonos compartidos y perfiles con documentos distintos. No se demostró que existan duplicados en producción.

En la búsqueda Java no aparecieron métodos literales findByDni, resolveOrCreatePassenger ni `findTopByPassengerId*`. Los equivalentes relevantes son los métodos anteriores y las consultas por entidad o teléfono.

## 2. Consultas y mappers que acceden al historial

| Consulta o consumidor | Alcance | Riesgo |
|---|---|---|
| [ReservationRepository.java:193-198](src/main/java/com/lunaris/ansenuza/domain/repository/ReservationRepository.java#L193-L198), findByPassengerPhone | Historial por teléfono | Alto al elegir automáticamente |
| [ReservationRepository.java:311-314](src/main/java/com/lunaris/ansenuza/domain/repository/ReservationRepository.java#L311-L314), findByPassengerOrderByTravelDateAscDepartureScheduleAscCreatedAtDesc | Historial por entidad Passenger, equivalente a filtrar por pasajero | Crítico para comprobantes |
| [AssistedChatService.java:54-88](src/main/java/com/lunaris/ansenuza/application/usecase/AssistedChatService.java#L54-L88), prefill | Primer viaje manual o especial y sesión | Mezcla de campos |
| [AssistedChatService.java:28-50](src/main/java/com/lunaris/ansenuza/application/usecase/AssistedChatService.java#L28-L50), editableGroup | Sesión o viaje futuro | Selección independiente |
| [AssistedReservationDraftService.java:29-47](src/main/java/com/lunaris/ansenuza/application/usecase/AssistedReservationDraftService.java#L29-L47) | Borrador por teléfono y UUID inferido | Identidad desactualizada |
| [ProcessPaymentReceiptUseCase.java:83-89](src/main/java/com/lunaris/ansenuza/application/usecase/ProcessPaymentReceiptUseCase.java#L83-L89) y [PersistPaymentReceiptUseCase.java:37-41](src/main/java/com/lunaris/ansenuza/application/usecase/PersistPaymentReceiptUseCase.java#L37-L41) | Primer pendiente elegible | Pago cruzado |
| [ReservationRepository.java:409-438](src/main/java/com/lunaris/ansenuza/domain/repository/ReservationRepository.java#L409-L438) | Reserva y grupo | Sin agregación por pasajero |
| [GetBillingPanelUseCase.java:80-103](src/main/java/com/lunaris/ansenuza/application/usecase/GetBillingPanelUseCase.java#L80-L103) | Código de grupo | Sin agregación por pasajero |

### Campos heredados

| Campo | Origen observado |
|---|---|
| passenger_id | Reutilización del perfil en alta manual |
| pickup_address, travel_date, return_date | [AssistedChatService.java:66-69](src/main/java/com/lunaris/ansenuza/application/usecase/AssistedChatService.java#L66-L69) |
| requires_invoice, departure_schedule | [AssistedChatService.java:71-73](src/main/java/com/lunaris/ansenuza/application/usecase/AssistedChatService.java#L71-L73) |
| reservationId | Borrador o inferencia en [AssistedReservationDraftService.java:41](src/main/java/com/lunaris/ansenuza/application/usecase/AssistedReservationDraftService.java#L41) |
| booking_group_code | Indirectamente por UUID en [ReservationService.java:110](src/main/java/com/lunaris/ansenuza/domain/model/service/ReservationService.java#L110) |
| route_direction | Opción del formulario o cálculo desde localidades posiblemente heredadas |
| billing_amount, approved_payment_amount, payment_verified | Sin copia directa desde el último viaje identificada en la precarga. Pueden pertenecer a un grupo seleccionado por error |

El DTO de [PassengerDetailsService.java:55-61](src/main/java/com/lunaris/ansenuza/application/usecase/PassengerDetailsService.java#L55-L61) contiene perfil, domicilio, notas y saldo. La recuperación de datos del viaje ocurre en la asistencia.

## 3. Pendientes de factura e importes

### 3.1. Viajes de enero ocultos en diciembre

[BillingViewController.java:44-47](src/main/java/com/lunaris/ansenuza/infrastructure/web/controller/BillingViewController.java#L44-L47), `panel`, usa el mes actual si falta un período válido.

```java
model.addAttribute("period", validPeriod(periodo) ? periodo : currentMonth);
```

[facturacion.html:112](src/main/resources/templates/facturacion.html#L112) aplica la clase CSS de ocultación.

```html
th:classappend="${period == 'todos' or (row.travelDate != null and #strings.startsWith(row.travelDate.toString(), period)) ? '' : 'd-none'}"
```

| Fecha del viaje | Período | Si supera los demás filtros |
|---|---|---|
| 2026-12-28 | 2026-12 | Visible |
| 2027-01-05 | 2026-12 | Oculta |
| 2027-01-05 | 2027-01 | Visible |
| 2027-01-05 | todos | Visible |

[GetBillingPanelUseCase.java:141-150](src/main/java/com/lunaris/ansenuza/application/usecase/GetBillingPanelUseCase.java#L141-L150), `resolveTravelDate`, prefiere la fecha del principal, luego la menor fecha activa y finalmente la creación del principal. Un principal equivocado puede desplazar el grupo de mes. Para verificarlo, consultar `periodo=todos` y `periodo=2027-01` sin modificar fechas operativas.

### 3.2. Elegibilidad y consolidación

[ReservationRepository.java:409-438](src/main/java/com/lunaris/ansenuza/domain/repository/ReservationRepository.java#L409-L438), `findPendingInvoiceReservations`, usa `LEFT JOIN FETCH r.passenger`. Acepta pago verificado, estado de pago PAID, estado CONFIRMED, importe reconocido positivo o comprobante válido. Excluye CANCELLED, CANCELED, REJECTED y EXPIRED.

El `NOT EXISTS` descarta una factura o marca de emisión de la misma reserva o grupo. La clave usa bookingGroupCode y, si falta, el código sin sufijo -IDA o -VUELTA. No hay GROUP BY passenger_id, límite por travel_date ni exigencia expresa de requiresInvoice en esta consulta. Una factura de otro grupo del mismo pasajero no debería excluir la nueva reserva. Confirmar con negocio si toda reserva confirmada debe entrar.

[GetBillingPanelUseCase.java:80-103](src/main/java/com/lunaris/ansenuza/application/usecase/GetBillingPanelUseCase.java#L80-L103), `consolidatePendingInvoices`, agrupa por baseCode, recarga con findReservationGroup(code) salvo claves UUID, excluye grupos con algún tramo emitido, conserva activos y descarta filas de importe no positivo. [GetBillingPanelUseCase.java:105-138](src/main/java/com/lunaris/ansenuza/application/usecase/GetBillingPanelUseCase.java#L105-L138), `toRow`, selecciona el principal, toma el primer perfil disponible y construye PendingInvoiceRow. Considera verificado el grupo si todos los tramos validan el pago. Solo entonces expone el aprobado.

### 3.3. Cálculo de importes ROUND_TRIP

| Concepto | Regla |
|---|---|
| Total acordado | [BookingInvoiceAmount.java:36-48](src/main/java/com/lunaris/ansenuza/domain/model/service/BookingInvoiceAmount.java#L36-L48) suma bases por tramo o cuenta una sola base compartida, más todos los extras. Rechaza bases compartidas incompatibles o esquemas mezclados |
| Facturable | [BookingInvoiceAmount.java:32-34](src/main/java/com/lunaris/ansenuza/domain/model/service/BookingInvoiceAmount.java#L32-L34) prioriza billingAmount del principal, incluso cero. Si es null, utiliza el total |
| Aprobado | [BookingInvoiceAmount.java:50-57](src/main/java/com/lunaris/ansenuza/domain/model/service/BookingInvoiceAmount.java#L50-L57) usa el total si todas las aprobaciones son null. Si alguna existe, sustituye cada null por amount + extraAmount |
| Registro de aprobación | [BookingInvoiceAmount.java:60-79](src/main/java/com/lunaris/ansenuza/domain/model/service/BookingInvoiceAmount.java#L60-L79) asigna la base compartida al principal y solo extras al otro tramo cuando corresponde registrar la contribución |
| Control de emisión | [BookingInvoiceAmount.java:82-87](src/main/java/com/lunaris/ansenuza/domain/model/service/BookingInvoiceAmount.java#L82-L87) rechaza diferencias entre aprobado y facturable |
| Reconocido por tramo | [Reservation.java:91-103](src/main/java/com/lunaris/ansenuza/domain/model/Reservation.java#L91-L103) usa amount + extraAmount si hay pago verificado. En otro caso usa recognizedPaidAmount o cero |
| Pendiente | [ReservationUpdatePricingService.java:184-187](src/main/java/com/lunaris/ansenuza/application/usecase/ReservationUpdatePricingService.java#L184-L187) suma saldos individuales, cada uno acotado a cero como mínimo |
| Reconocido en panel | [GetBillingPanelUseCase.java:122-137](src/main/java/com/lunaris/ansenuza/application/usecase/GetBillingPanelUseCase.java#L122-L137) calcula max(total del grupo − pendiente, 0) |

**Caso A. Base compartida y aprobación incompleta.**

| Tramo | amount | amount_is_group_total | approved_payment_amount | extra_amount |
|---|---:|---|---:|---:|
| IDA | 50.000 | true | 50.000 | 0 |
| VUELTA | 50.000 | true | NULL | 0 |

El algoritmo de approvedAmount devuelve 100.000 frente a 50.000 de total acordado. La segunda base entra al sustituir el valor nulo. Comprobar si existen estos datos históricos y si ambos tramos califican como verificados antes de atribuirles una alerta.

**Caso B. Reprecio de una reserva pagada.** [ReservationService.java:149-157](src/main/java/com/lunaris/ansenuza/domain/model/service/ReservationService.java#L149-L157) protege cambios de precio con pago parcial. [ReservationService.java:185-196](src/main/java/com/lunaris/ansenuza/domain/model/service/ReservationService.java#L185-L196) redistribuye el importe cuando no hay parcialidad, desactiva la base compartida y deja extras en el principal. El bloque llama a synchronizePaymentAndBilling(). Verificar el resultado persistido de billingAmount y approvedPaymentAmount antes y después de la edición. Una diferencia puede representar un saldo real. Conservar la aprobación histórica y registrar el ajuste.

**Caso C. Reconocimiento parcial.** El total deduplica bases compartidas y el saldo suma importes por tramo. Probar grupos con una seña, un tramo verificado y el otro pendiente, extras y bases compartidas. El reconocido del panel puede diferir de la suma de recognized_paid_amount.

## 4. Plan mínimo de corrección

### P0. Identidad e idempotencia

1. Separar CREATE y EDIT en los contratos del controlador, borrador y caso de uso. En CREATE generar un grupo nuevo sin UUID de reserva previo. En EDIT exigir UUID existente, pertenencia al grupo y autorización. Rechazar identidades ausentes, incompatibles o inexistentes sin insertar.
2. Sustituir la inferencia automática de [AssistedReservationDraftService.java:41](src/main/java/com/lunaris/ansenuza/application/usecase/AssistedReservationDraftService.java#L41) por selección explícita. Cargar datos e identidad de edición desde el mismo grupo. En alta precargar solo el perfil y ofrecer «Repetir viaje» como acción explícita.
3. Identificar cada borrador con draftId. Conservar operation, draftId, reservationId, bookingGroupCode e idempotencyKey al pasar entre vistas. Validar todo en backend. Impedir el envío de EDIT sin identidad también en frontend.
4. Diferenciar «Nueva reserva», «Editar reserva seleccionada» y «Repetir viaje anterior». Separar los borradores simultáneos del mismo chat.
5. Generar una clave de idempotencia por intención de alta y reutilizarla en reintentos. Resolver transaccionalmente solicitudes concurrentes en PostgreSQL. Misma clave y contenido devuelve el mismo grupo. Misma clave con contenido distinto devuelve conflicto.

### P0. Asociación de comprobantes

Priorizar UUID explícito, grupo explícito o código seleccionado en sesión, validando la pertenencia. Sin identificador, resolver automáticamente solo si hay un único grupo elegible. Ante varios grupos, solicitar selección. Aplicar la regla en ambos casos de uso de comprobantes. Bloquear y volver a validar el grupo al persistir.

### P1. Tramos, facturación e identidad

- Centralizar la elección del principal para edición, cobro, facturación, notificaciones y reprogramación. Evaluar primero ReservationUpdateState.primaryReservationId y revisar los estados históricos inferidos por sufijo. Si hace falta persistir el orden, distinguir LegRole.OUTBOUND/RETURN de RouteDirection.IDA/VUELTA.
- Separar indicadores mensuales de facturación emitida y pendientes de todos los períodos. Usar «Todos» por defecto para pendientes o un selector independiente y visible.
- Centralizar el cálculo en BookingInvoiceAmount. Contar la base compartida una vez, sumar extras, conservar aprobaciones y detectar contribuciones incompletas. Registrar diferencias como saldo, crédito o ajuste según la regla acordada.
- Unificar la resolución de perfiles en API, bot y carga manual. Priorizar UUID validado, documento inequívoco y teléfono canónico. Ante contradicción entre documento y teléfono, devolver un conflicto controlado. Evitar sobrescribir un perfil ambiguo.

## 5. Flyway y PostgreSQL

Propuestas sujetas a inspección de las restricciones reales, datos preexistentes y reglas de negocio antes de migrar.

| Propuesta | Objetivo | Prioridad |
|---|---|---|
| UNIQUE sobre idempotency_key en operaciones de alta | Evitar altas repetidas incluso concurrentes | P0 |
| PK o UNIQUE sobre draft_id | Separar borradores por operación y revisar unicidad previa por teléfono | P0 |
| UNIQUE sobre reservation_code si aún falta | Evitar colisiones de códigos de tramo | P0 |
| FK desde la operación a la reserva principal o entidad de grupo | Trazabilidad | P1 |
| CHECK de importes no negativos donde corresponda | Integridad contable | P1 |
| Índice sobre booking_group_code | Recuperación de tramos | P1 |
| Índice de teléfono canónico | Resolución de perfiles | P1 |

Evaluar unicidad parcial por grupo y rol solo en recorridos regulares con dos tramos, contemplando cancelaciones y regresos divididos. No imponer UNIQUE(passenger_id, travel_date), porque hay viajes distintos el mismo día. Antes de imponer unicidad al teléfono, revisar perfiles históricos y teléfonos compartidos.

## 6. Pruebas de integración propuestas

Usar SpringBootTest, PostgreSQL con Testcontainers, MockMvc y navegador para el recorrido Thymeleaf. Fijar el reloj en 28/12/2026, zona America/Argentina/Cordoba. Crear P1 con documento y teléfono argentinos de prueba.

| Grupo | Fecha | Viaje | Pago | Factura |
|---|---|---|---|---|
| G1 | 10/12/2026 | ONE_WAY finalizado | Aprobado | Emitida |
| G2 | 05/01/2027 | ROUND_TRIP salida | Aprobado | Pendiente |
| G2 | 10/01/2027 | ROUND_TRIP regreso | Aprobado | Pendiente |
| G3 | 15/01/2027 | ROUND_TRIP salida | Pendiente | Solicitada |
| G3 | 20/01/2027 | ROUND_TRIP regreso | Pendiente | Solicitada |

Persistir G1 y G2 antes de iniciar cada alta. Crear G3 durante la prueba o como preparación para las ediciones. Variar estados según el escenario. Usar domicilios, horarios y precios diferentes para detectar contaminación.

| ID | Acción | Resultado esperado |
|---|---|---|
| T01 | Alta con P1 existente | Reutiliza P1 y crea solo G3 |
| T02 | Crear G3 con G2 futura | No hereda datos operativos de G2 |
| T03 | Guardar borrador y pasar al formulario completo | Sin nuevas filas en reservations |
| T04 | Editar G3 desde split-view | Conserva UUID de ambos tramos y código de grupo |
| T05 | Editar G3 con G2 anterior y seleccionable | G2 intacta |
| T06 | Enviar EDIT sin reservationId | Error de dominio y cero INSERT |
| T07 | Repetir POST con misma clave | Un único grupo |
| T08 | Dos POST concurrentes con misma clave | Un único grupo persistido |
| T09 | Recuperar borrador de G2 al editar G3 | Rechaza identidad incompatible |
| T10 | Aprobar comprobante de G3 con G2 pendiente | Solo cambia G3 |
| T11 | Recibir comprobante sin grupo con varios candidatos | Solicita selección |
| T12 | Facturar G1 y consultar pendientes | G2 y G3 independientes si son elegibles |
| T13 | Consultar periodo=2027-01 | Visibles los grupos elegibles de enero |
| T14 | Consultar periodo=todos | Visibles todos los pendientes elegibles |
| T15 | ROUND_TRIP desde Córdoba | Primer tramo VUELTA y segundo IDA, fechas correctas |
| T16 | Editar solo el pago | Conserva fechas, recorridos y horarios |
| T17 | Base compartida de 50.000 sin extras | Total 50.000 |
| T18 | Base compartida con aprobación incompleta | Sin duplicar la base, inconsistencia identificada |
| T19 | Dos tramos de 25.000 y extra de 5.000 | Total 55.000 sin importe facturable explícito |
| T20 | Cambiar precio después de aprobar | Conserva aprobación histórica y registra diferencia |
| T21 | Teléfono local, 549 y +549 equivalentes | Mismo perfil |
| T22 | Documento y teléfono de UUID diferentes | Conflicto controlado |

### Aserciones de aislamiento

Capturar copias independientes antes de la operación y recargar desde PostgreSQL tras vaciar el contexto JPA. Comparar ambos tramos, importes, comprobantes y facturas. Ejemplo para edición de G3:

```java
assertThat(groupsAfter).hasSameSizeAs(groupsBefore);
assertThat(g3After.getBookingGroupCode()).isEqualTo(g3Before.getBookingGroupCode());
assertThat(g2After).usingRecursiveComparison().isEqualTo(g2Before);
assertThat(g1After).usingRecursiveComparison().isEqualTo(g1Before);
```

**Verificación local.** La suite existente ejecutada con `./mvnw test` informó BUILD SUCCESS, 956 pruebas contabilizadas, 0 fallos, 0 errores y 19 omitidas. Los 22 escenarios anteriores son propuestas de cobertura y no se implementaron en esta auditoría.

## 7. Orden de intervención y verificación en producción

1. Unificar la precarga y la selección del grupo.
2. Separar alta y edición e incorporar idempotencia.
3. Asociar comprobantes al grupo explícito.
4. Corregir la visibilidad por período.
5. Unificar el criterio del tramo principal.
6. Reconciliar importes y aprobaciones.
7. Revisar perfiles históricos antes de normalizarlos.

Para establecer la causa concreta de SAN-COR-001 y SAN-COR-003, correlacionar UUID de tramos, grupo, fecha de creación, código de sesión, borrador y solicitudes de guardado. Comparar el UUID al salir del chat, al recuperar el borrador y al enviar el formulario. Distinguir dos altas de una edición equivocada. Verificar las filas de facturación con todos los períodos y comparar importes antes y después de aprobar. Evitar exponer teléfonos, documentos y comprobantes en registros de diagnóstico.

**Conclusión.** El pasajero identifica a la persona, el grupo identifica el viaje y el UUID identifica el tramo. El riesgo mejor sustentado para pasajeros recurrentes está en elegir datos e identidad mediante consultas independientes. El filtro mensual explica por separado la invisibilidad de enero. La secuencia de duplicación y la causa de cada diferencia contable requieren evidencia de producción.
