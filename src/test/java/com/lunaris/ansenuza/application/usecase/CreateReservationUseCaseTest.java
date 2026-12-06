          
                                                                                                                                                          
    package com.lunaris.ansenuza.application.usecase;                                                                                                     
                                                                                                                                                          
    import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import com.lunaris.ansenuza.domain.model.Fare;
import com.lunaris.ansenuza.domain.model.Passenger;
import com.lunaris.ansenuza.domain.model.Promotion;
import com.lunaris.ansenuza.domain.model.Reservation;
import com.lunaris.ansenuza.domain.model.ReservationSource;
import com.lunaris.ansenuza.domain.model.service.PricingAndScheduleService;
import com.lunaris.ansenuza.domain.model.service.PromotionService;
import com.lunaris.ansenuza.domain.model.service.ReservationService;
import com.lunaris.ansenuza.domain.model.service.SameDayBookingPolicy;
import com.lunaris.ansenuza.domain.repository.BusinessParameterRepository;
import com.lunaris.ansenuza.domain.repository.FareRepository;
import com.lunaris.ansenuza.domain.repository.LocalityRepository;
import com.lunaris.ansenuza.domain.repository.PassengerRepository;
import com.lunaris.ansenuza.domain.repository.ReservationEventRepository;
import com.lunaris.ansenuza.domain.repository.ReservationRepository;
import com.lunaris.ansenuza.infrastructure.web.dto.reservation.CreateReservationRequest;                                                              
                                                                                                                                                          
    class CreateReservationUseCaseTest {                                                                                                                  

        @Test
        void explicitSeatCountIsRecheckedUnderTheCanonicalCapacityLock() {
            var passengerRepository = mock(PassengerRepository.class);
            var reservations = mock(ReservationRepository.class);
            var pricing = mock(PricingAndScheduleService.class);
            var locks = mock(com.lunaris.ansenuza.domain.repository.CapacityLockRepository.class);
            var passenger = Passenger.builder().id(UUID.randomUUID()).build();
            var date = LocalDate.of(2090, 1, 1);
            var command = new CreateReservationRequest(passenger.getId(), date, "Morteros", "Mitre 123",
                    "Córdoba", false, null, false, "08:00", 2, null, ReservationSource.WEB);
            String key = date + "|08:00|OUTBOUND";
            when(pricing.departureSchedules()).thenReturn(List.of("03:00 AM", "08:00 AM"));
            when(pricing.calculateReservationAmount("Morteros", "Córdoba", false, 2))
                    .thenReturn(new BigDecimal("10000"));
            when(locks.findForUpdate(key)).thenReturn(mock(com.lunaris.ansenuza.domain.model.CapacityLock.class));
            when(reservations.countReservedSeats(date, "08:00 AM")).thenReturn(18L);
            var domain = new ReservationService(reservations, mock(ReservationEventRepository.class),
                    passengerRepository, mock(OnboardPassengerUseCase.class), locks, pricing);
            var useCase = new CreateReservationUseCase(domain, passengerRepository, pricing,
                    mock(SameDayBookingPolicy.class));

            org.junit.jupiter.api.Assertions.assertThrows(
                    com.lunaris.ansenuza.domain.exception.SeatCapacityExceededException.class,
                    () -> useCase.executeWithSeatCount(command, passenger));

            var order = inOrder(locks, reservations);
            order.verify(locks).findForUpdate(key);
            order.verify(reservations).countReservedSeats(date, "08:00 AM");
            verify(reservations, never()).save(any());
        }

        @Test
        void createsPassengerFromFullNameAndMapsOriginAliasForFareCalculation() throws Exception {
            PassengerRepository passengerRepository = mock(PassengerRepository.class);
            ReservationRepository reservationRepository = mock(ReservationRepository.class);
            FareRepository fareRepository = mock(FareRepository.class);
            when(passengerRepository.findByPhone("543511111111")).thenReturn(Optional.empty());
            when(passengerRepository.saveAndFlush(any(Passenger.class))).thenAnswer(invocation -> invocation.getArgument(0));
            when(fareRepository.findByLocalityNameIgnoreCase("Ansenuza")).thenReturn(Optional.of(
                    Fare.builder().localityName("Ansenuza").amount(new BigDecimal("96000")).build()));
            when(reservationRepository.countSequenceByRouteAndDate(any(), any(), any())).thenReturn(0L);
            when(reservationRepository.existsByReservationCode(any())).thenReturn(false);
            when(reservationRepository.save(any(Reservation.class))).thenAnswer(invocation -> invocation.getArgument(0));

            PricingAndScheduleService pricingService = new PricingAndScheduleService(
                    fareRepository, mock(LocalityRepository.class),
                    mock(BusinessParameterRepository.class), reservationRepository);
            CreateReservationUseCase useCase = new CreateReservationUseCase(
                    new ReservationService(reservationRepository, mock(ReservationEventRepository.class),
                            passengerRepository, mock(com.lunaris.ansenuza.application.usecase.OnboardPassengerUseCase.class)),
                    passengerRepository, pricingService, mock(SameDayBookingPolicy.class));
            String json = """
                    {"fullName":"juna fenogloi","phone":"3511111111","documentId":"30111222",
                     "date":"2026-08-01","origin":"Ansenuza","pickupAddress":"Belgrano 10",
                     "destination":"Córdoba","scheduleBlock":"08:00 AM","seats":1,"roundTrip":false}
                    """;
            CreateReservationRequest request = new com.fasterxml.jackson.databind.ObjectMapper()
                    .findAndRegisterModules().readValue(json, CreateReservationRequest.class);

            Reservation result = useCase.execute(request);

            assertEquals("juna", result.getPassenger().getFirstName());
            assertEquals("fenogloi", result.getPassenger().getLastName());
            assertEquals("Ansenuza", result.getPickupLocality());
            assertEquals("30111222", result.getPassenger().getCuil());
            assertEquals("Belgrano 10", result.getPassenger().getAddress());
            assertEquals("08:00 AM", result.getDepartureSchedule());
            assertEquals("ANS-COR-001", result.getReservationCode());
            assertEquals(new BigDecimal("56000.00"), result.getAmount());
        }

        @Test
        void fallsBackToCreatingAndPersistingPassengerWhenSubmittedIdDoesNotExist() {
            UUID missingPassengerId = UUID.randomUUID();
            PassengerRepository passengerRepository = mock(PassengerRepository.class);
            ReservationRepository reservationRepository = mock(ReservationRepository.class);
            when(passengerRepository.findById(missingPassengerId)).thenReturn(Optional.empty());
            when(passengerRepository.findByPhone("543511111111")).thenReturn(Optional.empty());
            when(passengerRepository.saveAndFlush(any(Passenger.class)))
                    .thenAnswer(invocation -> invocation.getArgument(0));
            when(reservationRepository.countSequenceByRouteAndDate(any(), any(), any())).thenReturn(0L);
            when(reservationRepository.existsByReservationCode(any())).thenReturn(false);
            when(reservationRepository.save(any(Reservation.class)))
                    .thenAnswer(invocation -> invocation.getArgument(0));

            FareRepository fareRepository = mock(FareRepository.class);
            when(fareRepository.findByLocalityNameIgnoreCase("Morteros")).thenReturn(Optional.of(
                    Fare.builder().localityName("Morteros").amount(new BigDecimal("100000")).build()));
            PricingAndScheduleService pricingService = new PricingAndScheduleService(
                    fareRepository, mock(LocalityRepository.class), mock(BusinessParameterRepository.class),
                    reservationRepository);
            CreateReservationUseCase useCase = new CreateReservationUseCase(
                    new ReservationService(reservationRepository, mock(ReservationEventRepository.class),
                            passengerRepository,
                            mock(com.lunaris.ansenuza.application.usecase.OnboardPassengerUseCase.class)),
                    passengerRepository, pricingService, mock(SameDayBookingPolicy.class));
            CreateReservationRequest request = new CreateReservationRequest(
                    missingPassengerId, "Juan Perez", "3511111111", "30111222",
                    LocalDate.of(2026, 8, 20), "Morteros", "Belgrano 10", "Córdoba", "08:00 AM",
                    false, null, false, null, 1, null, ReservationSource.WEB, null, null);

            Reservation result = useCase.execute(request);

            assertEquals("543511111111", result.getPassenger().getPhone());
            assertEquals("Juan", result.getPassenger().getFirstName());
            var persistenceOrder = inOrder(passengerRepository, reservationRepository);
            persistenceOrder.verify(passengerRepository).saveAndFlush(result.getPassenger());
            persistenceOrder.verify(reservationRepository).save(any(Reservation.class));
        }
                                                                                                                                                          
        @Test                                                                                                                                             
        void executeCalculatesPassengerCountFromCompanionNames() {
            UUID passengerId = UUID.randomUUID();                                                                                                         
            Passenger passenger = Passenger.builder()                                                                                                     
                    .id(passengerId)                                                                                                                      
                    .firstName("Juan")                                                                                                                    
                    .lastName("Perez")                                                                                                                    
                    .phone("1234567890")                                                                                                                  
                    .build();                                                                                                                             
                                                                                                                                                          
            PassengerRepository passengerRepository = mock(PassengerRepository.class);                                                                    
            when(passengerRepository.findById(passengerId)).thenReturn(Optional.of(passenger));                                                           
            when(passengerRepository.save(any(Passenger.class)))
                    .thenAnswer(invocation -> invocation.getArgument(0));
                                                                                                                                                          
            FareRepository fareRepository = mock(FareRepository.class);                                                                                   
            when(fareRepository.findByLocalityNameIgnoreCase("Morteros")).thenReturn(Optional.of(                                                         
                    Fare.builder()                                                                                                                        
                            .localityName("Morteros")                                                                                                     
                            .amount(new BigDecimal("100000"))                                                                                             
                            .build()                                                                                                                      
            ));                                                                                                                                           
                                                                                                                                                          
            LocalityRepository localityRepository = mock(LocalityRepository.class);                                                                       
            BusinessParameterRepository businessParameterRepository = mock(BusinessParameterRepository.class);                                            
            ReservationRepository reservationRepository = mock(ReservationRepository.class);                                                              
                                                                                                                                                          
            PricingAndScheduleService pricingService = new PricingAndScheduleService(                                                                     
                    fareRepository,                                                                                                                       
                    localityRepository,                                                                                                                   
                    businessParameterRepository,                                                                                                          
                    reservationRepository                                                                                                                 
            );                                                                                                                                            
                                                                                                                                                          
            ReservationEventRepository reservationEventRepository = mock(ReservationEventRepository.class);                                               
            ReservationService reservationService = new ReservationService(                                                                               
                    reservationRepository,                                                                                                                
                    reservationEventRepository,                                                                                                           
                    passengerRepository,
                    mock(com.lunaris.ansenuza.application.usecase.OnboardPassengerUseCase.class)
            );                                                                                                                                            
                                                                                                                                                          
            when(reservationRepository.countSequenceByRouteAndDate(any(), any(), any())).thenReturn(0L);                                                  
            when(reservationRepository.existsByReservationCode(any())).thenReturn(false);                                                                 
                                                                                                                                                          
            ArgumentCaptor<Reservation> reservationCaptor = ArgumentCaptor.forClass(Reservation.class);                                                   
            when(reservationRepository.save(reservationCaptor.capture())).thenAnswer(invocation -> invocation.getArgument(0));                            
                                                                                                                                                          
            CreateReservationUseCase useCase = new CreateReservationUseCase(                                                                              
                    reservationService,                                                                                                                   
                    passengerRepository,                                                                                                                  
                    pricingService,
                    mock(SameDayBookingPolicy.class)
            );                                                                                                                                            
                                                                                                                                                          
            CreateReservationRequest request = new CreateReservationRequest(                                                                              
                    passengerId,                                                                                                                          
                    LocalDate.of(2026, 6, 30),                                                                                                            
                    "Morteros",                                                                                                                           
                    "Av. San Martín 123",                                                                                                                 
                    "Córdoba",                                                                                                                            
                    false,                                                                                                                                
                    null,                                                                                                                                 
                    false,                                                                                                                                
                    "nota",                                                                                                                               
                    2,                                                                                                                                    
                    "Ana, Luis",
                    null
            );                                                                                                                                            
                                                                                                                                                          
            Reservation result = useCase.execute(request);                                                                                                
            Reservation persisted = reservationCaptor.getValue();                                                                                         
                                                                                                                                                          
            assertSame(persisted, result);                                                                                                                
            assertEquals(new BigDecimal("174000.00"), persisted.getAmount());
            assertEquals(3, persisted.getPassengerCount());
            assertEquals("PENDING_PAYMENT", persisted.getStatus());
            assertEquals("MOR-COR-001", persisted.getReservationCode());
            assertEquals(ReservationSource.WEB, persisted.getSource());
            assertSame(passenger, persisted.getPassenger());                                                                                              
        }                                                                                                                                                 

        @Test
        void airportReservationRemainsPendingWithoutCalculatingFare() {
            UUID passengerId = UUID.randomUUID();
            Passenger passenger = Passenger.builder().id(passengerId).firstName("Ana")
                    .lastName("Pérez").phone("543511112222").build();
            PassengerRepository passengers = mock(PassengerRepository.class);
            ReservationService reservations = mock(ReservationService.class);
            PricingAndScheduleService pricing = mock(PricingAndScheduleService.class);
            when(passengers.findById(passengerId)).thenReturn(Optional.of(passenger));
            when(passengers.save(any(Passenger.class)))
                    .thenAnswer(invocation -> invocation.getArgument(0));
            when(reservations.saveReservationFlow(any(Reservation.class)))
                    .thenAnswer(invocation -> {
                        Reservation saved = invocation.getArgument(0);
                        return List.of(saved);
                    });
            CreateReservationUseCase useCase = new CreateReservationUseCase(
                    reservations, passengers, pricing, mock(SameDayBookingPolicy.class));
            CreateReservationRequest request = new CreateReservationRequest(
                    passengerId, LocalDate.of(2026, 9, 1), "Córdoba", "Av. Colón 100",
                    "Aeropuerto Internacional Pajas Blancas", false, null, false,
                    null, 1, null, ReservationSource.WEB);

            Reservation result = useCase.execute(request);

            assertEquals(BigDecimal.ZERO, result.getAmount());
            assertEquals("PENDING", result.getStatus());
            verify(pricing, never()).calculateTripPrice(anyString(), anyBoolean(), anyInt());
            verify(reservations).saveReservationFlow(result);
        }

        @Test
        void persistsPromotionSnapshotWithoutConsumingItBeforePaymentConfirmation() {
            UUID passengerId = UUID.randomUUID();
            UUID promotionId = UUID.randomUUID();
            Passenger passenger = Passenger.builder().id(passengerId).firstName("Ana")
                    .lastName("Pérez").phone("543511112222").build();
            Promotion promotion = new Promotion();
            promotion.setId(promotionId);
            promotion.setCode("1234");
            promotion.setDiscountPercentage(25);
            PassengerRepository passengers = mock(PassengerRepository.class);
            ReservationService reservations = mock(ReservationService.class);
            PricingAndScheduleService pricing = mock(PricingAndScheduleService.class);
            PromotionService promotions = mock(PromotionService.class);
            when(passengers.findById(passengerId)).thenReturn(Optional.of(passenger));
            when(passengers.save(any(Passenger.class))).thenAnswer(invocation -> invocation.getArgument(0));
            when(pricing.calculateTripPrice("Morteros", false, 1))
                    .thenReturn(new BigDecimal("10000.00"));
            when(promotions.requireAvailable("1234", passenger.getPhone())).thenReturn(promotion);
            when(promotions.calculateDiscount(new BigDecimal("10000.00"), 25))
                    .thenReturn(new BigDecimal("2500.00"));
            when(reservations.saveReservationFlow(any(Reservation.class)))
                    .thenAnswer(invocation -> {
                        Reservation saved = invocation.getArgument(0);
                        return List.of(saved);
                    });
            CreateReservationUseCase useCase = new CreateReservationUseCase(
                    reservations, passengers, pricing, mock(SameDayBookingPolicy.class), promotions);
            CreateReservationRequest request = new CreateReservationRequest(
                    passengerId, null, null, null, LocalDate.of(2026, 9, 1),
                    "Morteros", "Belgrano 10", "Córdoba", "08:00 AM",
                    false, null, false, null, 1, null, ReservationSource.WEB, null, "1234");

            Reservation result = useCase.execute(request);

            assertEquals(new BigDecimal("7500.00"), result.getAmount());
            assertEquals(new BigDecimal("2500.00"), result.getDiscountAmount());
            assertEquals(promotionId, result.getPromotionId());
            assertEquals("1234", result.getPromotionCode());
            assertEquals(25, result.getPromotionDiscountPercentage());
            verify(promotions, never()).consume(anyString(), anyString());
            verify(promotions, never()).consumeIfAvailable(anyString(), anyString());
        }
    }
