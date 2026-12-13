package com.bhagwat.scm.customerService.command;

import com.bhagwat.scm.customerService.command.controller.CustomerProfileController;
import com.bhagwat.scm.customerService.command.controller.CustomerRepublishController;
import com.bhagwat.scm.customerService.command.entity.Address;
import com.bhagwat.scm.customerService.command.entity.Customer;
import com.bhagwat.scm.customerService.command.repository.JpaCustomerRepository;
import com.bhagwat.scm.customerService.command.service.CustomerCommandService;
import com.bhagwat.scm.customerService.dto.AddressDto;
import com.bhagwat.scm.customerService.keycloak.KeycloakCustomerSync;
import com.bhagwat.scm.customerService.security.InternalKeyGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import java.util.ArrayList;
import java.util.Optional;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** What locationManager follows: every change to a customer's addresses is published (CUSTOMER_UPDATED with the addresses), and a customer can be sent again on request. */
class AddressChangesArePublishedTest {
    private JpaCustomerRepository repo;
    private CustomerCommandService commands;
    private CustomerProfileController profile;
    private Customer customer;
    private final UUID id = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        repo = mock(JpaCustomerRepository.class);
        commands = mock(CustomerCommandService.class);
        profile = new CustomerProfileController(repo, mock(KeycloakCustomerSync.class), commands);
        customer = new Customer();
        customer.setId(id);
        customer.setAddresses(new ArrayList<>());
        when(repo.findById(id)).thenReturn(Optional.of(customer));
        when(repo.save(any())).thenAnswer(i -> i.getArgument(0));
    }

    private AddressDto dto(String pin, boolean primary) {
        AddressDto d = new AddressDto();
        d.setPincode(pin); d.setPrimaryAddress(primary); d.setCity("Bengaluru");
        return d;
    }

    @Test
    void addingChangingMakingPrimaryAndRemovingAnAddressEachPublishOnce() {
        profile.addAddress(id, dto("560056", true));
        verify(commands, times(1)).publishCustomerChanged(customer);
        Address a = customer.getAddresses().get(0);
        a.setAddressId(UUID.randomUUID());
        profile.updateAddress(id, a.getAddressId(), dto("570001", true));
        verify(commands, times(2)).publishCustomerChanged(customer);
        profile.setPrimary(id, a.getAddressId());
        verify(commands, times(3)).publishCustomerChanged(customer);
        Address b = new Address(); b.setAddressId(UUID.randomUUID()); b.setPincode("560040");
        customer.getAddresses().add(b);
        profile.deleteAddress(id, b.getAddressId());
        verify(commands, times(4)).publishCustomerChanged(customer);
    }

    @Test
    void aFailedChangePublishesNothing() {
        assertThrows(RuntimeException.class, () -> profile.updateAddress(id, UUID.randomUUID(), dto("570001", true)));
        verify(commands, never()).publishCustomerChanged(any());
    }

    @Test
    void republishSendsEachCustomerAndOnlyForTheServiceKey() {
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(i -> ((TransactionCallback<?>) i.getArgument(0)).doInTransaction(mock(TransactionStatus.class)));
        when(repo.findAll()).thenReturn(java.util.List.of(customer));
        CustomerRepublishController c = new CustomerRepublishController(repo, commands, tx, new InternalKeyGuard("secret", false));
        assertEquals(1, c.republish("secret", null).getBody().get("republished"));
        verify(commands).publishCustomerChanged(customer);
        assertThrows(ResponseStatusException.class, () -> c.republish("wrong", null));
        assertThrows(ResponseStatusException.class, () -> c.republish(null, null));
        verifyNoMoreInteractions(commands);
    }
}
