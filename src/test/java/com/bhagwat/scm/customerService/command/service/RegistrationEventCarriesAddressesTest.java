package com.bhagwat.scm.customerService.command.service;

import com.bhagwat.scm.customerService.command.entity.Address;
import com.bhagwat.scm.customerService.command.entity.Customer;
import com.bhagwat.scm.customerService.dto.CustomerDto;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import java.util.ArrayList;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/** The customer in the CUSTOMER_CREATED event carries its addresses, with the pin code and the primary flag: followers place the customer by them. */
class RegistrationEventCarriesAddressesTest {
    @Test
    void theEventCustomerHasItsAddresses() {
        AuthService service = Mockito.mock(AuthService.class, Mockito.CALLS_REAL_METHODS);
        Customer c = new Customer();
        c.setId(UUID.randomUUID()); c.setUsername("bulkcust1");
        Address a = new Address();
        a.setAddressId(UUID.randomUUID()); a.setPincode("561203"); a.setCity("Devanahalli"); a.setPrimaryAddress(true); a.setLatitude(13.2); a.setLongitude(77.7);
        c.setAddresses(new ArrayList<>(java.util.List.of(a)));
        CustomerDto dto = service.toDto(c);
        assertEquals(1, dto.getAddresses().size());
        assertEquals("561203", dto.getAddresses().get(0).getPincode());
        assertTrue(dto.getAddresses().get(0).isPrimaryAddress());
        c.setAddresses(null);
        assertTrue(service.toDto(c).getAddresses().isEmpty(), "a customer with no address has an empty list, not null");
    }
}
