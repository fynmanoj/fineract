
package org.apache.fineract.infrastructure.bulkimport.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.fineract.infrastructure.core.service.SearchParameters;
import org.apache.fineract.portfolio.loanaccount.domain.LoanStatus;
import org.junit.jupiter.api.Test;

class BulkImportWorkbookPopulatorServiceImplTest {

    @Test
    void shouldFilterActiveLoansForSelectedOffice() {
        Long officeId = 1L;

        SearchParameters searchParameters = BulkImportWorkbookPopulatorServiceImpl
                .buildActiveLoanSearchParameters(officeId);

        assertThat(searchParameters.getOfficeId()).isEqualTo(officeId);
        assertThat(searchParameters.getStatus()).isEqualTo(LoanStatus.ACTIVE.getValue().toString());
    }

    @Test
    void shouldFilterActiveLoansWhenNoOfficeIsSelected() {
        SearchParameters searchParameters = BulkImportWorkbookPopulatorServiceImpl
                .buildActiveLoanSearchParameters(null);

        assertThat(searchParameters.getOfficeId()).isNull();
        assertThat(searchParameters.getStatus()).isEqualTo(LoanStatus.ACTIVE.getValue().toString());
    }
}
