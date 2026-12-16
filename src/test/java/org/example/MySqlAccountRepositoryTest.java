package org.example;

import java.sql.SQLException;
import org.example.common.AccountPersistenceException;
import org.example.common.DuplicateAccountException;
import org.example.dto.NewCustomer;
import org.example.repository.MySqlAccountRepository;
import org.example.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MySqlAccountRepositoryTest {
    private final UserRepository users = mock(UserRepository.class);
    private final MySqlAccountRepository repository = new MySqlAccountRepository(users);
    private final NewCustomer customer = new NewCustomer(
            "Customer", "customer@example.com", "0900000001", "hashed-pass");

    @ParameterizedTest
    @ValueSource(strings = {"uq_users_email", "uq_users_phone"})
    void duplicateAccountConstraintsUseSharedConflictException(String constraint) {
        when(users.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException("insert failed",
                new SQLException("Duplicate entry for key '" + constraint + "'", "23000", 1062)));

        assertThrows(DuplicateAccountException.class, () -> repository.createCustomer(customer));
    }

    @ParameterizedTest
    @CsvSource({"1062,other_unique_key", "1205,uq_users_email", "0,uq_users_phone"})
    void unrelatedSqlFailuresRemainPersistenceErrors(int errorCode, String constraint) {
        var cause = new DataIntegrityViolationException("insert failed",
                new SQLException("Failure for key '" + constraint + "'", "23000", errorCode));
        when(users.saveAndFlush(any())).thenThrow(cause);

        var error = assertThrows(AccountPersistenceException.class, () -> repository.createCustomer(customer));
        assertSame(cause, error.getCause());
    }

    @Test
    void databaseFailuresPreserveCauseAcrossRepositoryOperations() {
        var cause = new DataAccessResourceFailureException("database unavailable");
        when(users.existsByEmailOrPhone(customer.email(), customer.phone())).thenThrow(cause);
        when(users.findByEmail(customer.email())).thenThrow(cause);
        when(users.saveAndFlush(any())).thenThrow(cause);

        assertSame(cause, assertThrows(AccountPersistenceException.class,
                () -> repository.existsByEmailOrPhone(customer.email(), customer.phone())).getCause());
        assertSame(cause, assertThrows(AccountPersistenceException.class,
                () -> repository.findCredentialByEmail(customer.email())).getCause());
        assertSame(cause, assertThrows(AccountPersistenceException.class,
                () -> repository.createCustomer(customer)).getCause());
    }
}
