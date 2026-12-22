/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.fineract.integrationtests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.apache.fineract.client.models.GetJournalEntriesTransactionIdResponse;
import org.apache.fineract.client.models.GetLoansLoanIdLoanChargePaidByData;
import org.apache.fineract.client.models.GetLoansLoanIdResponse;
import org.apache.fineract.client.models.GetLoansLoanIdTransactions;
import org.apache.fineract.client.models.JournalEntryTransactionItem;
import org.apache.fineract.client.models.PostLoanProductsRequest;
import org.apache.fineract.client.models.PostLoansResponse;
import org.apache.fineract.integrationtests.common.ClientHelper;
import org.apache.fineract.integrationtests.common.Utils;
import org.apache.fineract.integrationtests.common.accounting.Account;
import org.apache.fineract.integrationtests.common.accounting.PeriodicAccrualAccountingHelper;
import org.apache.fineract.integrationtests.common.charges.ChargesHelper;
import org.apache.fineract.integrationtests.common.loans.LoanTransactionHelper;
import org.junit.jupiter.api.Test;

/**
 * SSP-44: "Meltdown in advanced accounting... sum of all charges is not equal to the fee charge for a transaction".
 *
 * Disbursement (DISBURSEMENT time type) charges are collected and recognised as fee income by the "Repayment (at time
 * of disbursement)" transaction. No separate accrual transaction must be created for them: such an accrual had a fee
 * portion but no charge allocation (m_loan_charge_paid_by) and no journal entries, and reversing it (interest
 * recalculation, undo disbursal) failed the advanced accounting validation.
 */
public class LoanDisbursementChargeAccountingTest extends BaseLoanIntegrationTest {

    private static final int ACCRUAL_PERIODIC = 3;
    private static final int ACCRUAL_UPFRONT = 4;
    private static final int INTEREST_CALCULATION_PERIOD_DAILY = 0;
    private static final int COMPOUNDING_METHOD_NONE = 0;
    private static final int RESCHEDULE_STRATEGY_REDUCE_EMI_AMOUNT = 3;
    private static final int RECALCULATION_FREQUENCY_DAILY = 2;
    private static final String DISBURSEMENT_DATE = "01 January 2023";
    private static final double PRINCIPAL = 1000.0;
    private static final double DISBURSEMENT_FEE = 10.0;
    private static final double SPECIFIED_DUE_DATE_FEE = 20.0;
    private static final String REPAYMENT_AT_DISBURSEMENT = "Repayment (at time of disbursement)";

    private final PeriodicAccrualAccountingHelper periodicAccrualAccountingHelper = new PeriodicAccrualAccountingHelper(requestSpec,
            responseSpec);

    @Test
    public void disbursementCharge_periodicAccrual_noArtificialAccrual_feeIncomeRecognisedOnceByRepaymentAtDisbursement() {
        runAt(DISBURSEMENT_DATE, () -> {
            Long productId = createProduct(ACCRUAL_PERIODIC, 0.0);
            Long loanId = applyAndApproveLoanWithRecalculation(productId, 0.0);
            Long disbursementLoanChargeId = addDisbursementCharge(loanId);

            disburseLoan(loanId, BigDecimal.valueOf(PRINCIPAL), DISBURSEMENT_DATE);

            verifyRepaymentAtDisbursementAllocatesCharge(loanId, disbursementLoanChargeId);
            // fee income is recognised exactly once, by the repayment at disbursement; no fee receivable is created
            verifyJournalEntries(loanId, //
                    journalEntry(PRINCIPAL, loansReceivableAccount, "DEBIT"), //
                    journalEntry(PRINCIPAL, suspenseClearingAccount, "CREDIT"), //
                    journalEntry(DISBURSEMENT_FEE, feeIncomeAccount, "CREDIT"), //
                    journalEntry(DISBURSEMENT_FEE, suspenseClearingAccount, "DEBIT") //
            );
            verifyNoAccrualForDisbursementCharge(loanId);
            verifyTransactions(loanId, //
                    transaction(PRINCIPAL, "Disbursement", DISBURSEMENT_DATE), //
                    transaction(DISBURSEMENT_FEE, REPAYMENT_AT_DISBURSEMENT, DISBURSEMENT_DATE) //
            );
        });
    }

    @Test
    public void disbursementCharge_periodicAccrual_dailyInterestRecalculation_sameDayRepayment_succeeds() {
        runAt(DISBURSEMENT_DATE, () -> {
            Long productId = createProduct(ACCRUAL_PERIODIC, 0.0);
            Long loanId = applyAndApproveLoanWithRecalculation(productId, 0.0);
            addDisbursementCharge(loanId);
            disburseLoan(loanId, BigDecimal.valueOf(PRINCIPAL), DISBURSEMENT_DATE);

            // 500 does not match the outstanding amount of the current installment, so the schedule is regenerated with
            // interest recalculation and the existing transactions are reprocessed
            makeRepaymentExpectingSuccess(loanId, 500.0, DISBURSEMENT_DATE);

            verifyTransactions(loanId, //
                    transaction(PRINCIPAL, "Disbursement", DISBURSEMENT_DATE), //
                    transaction(DISBURSEMENT_FEE, REPAYMENT_AT_DISBURSEMENT, DISBURSEMENT_DATE), //
                    transaction(500.0, "Repayment", DISBURSEMENT_DATE) //
            );
            verifyJournalEntries(loanId, //
                    journalEntry(PRINCIPAL, loansReceivableAccount, "DEBIT"), //
                    journalEntry(PRINCIPAL, suspenseClearingAccount, "CREDIT"), //
                    journalEntry(DISBURSEMENT_FEE, feeIncomeAccount, "CREDIT"), //
                    journalEntry(DISBURSEMENT_FEE, suspenseClearingAccount, "DEBIT"), //
                    journalEntry(500.0, loansReceivableAccount, "CREDIT"), //
                    journalEntry(500.0, suspenseClearingAccount, "DEBIT") //
            );
            verifyLedgerConsistentWithLoanTransactions(loanId, DISBURSEMENT_FEE);
        });
    }

    @Test
    public void disbursementCharge_periodicAccrual_dailyInterestRecalculation_backdatedRepayment_regeneratesAccrualsConsistently() {
        runAt(DISBURSEMENT_DATE, () -> {
            Long productId = createProduct(ACCRUAL_PERIODIC, 1.0);
            Long loanId = applyAndApproveLoanWithRecalculation(productId, 1.0);
            addDisbursementCharge(loanId);
            disburseLoan(loanId, BigDecimal.valueOf(PRINCIPAL), DISBURSEMENT_DATE);

            updateBusinessDate("15 February 2023");
            periodicAccrualAccountingHelper.runPeriodicAccrualAccounting("15 February 2023");

            List<GetLoansLoanIdTransactions> accrualsBeforeRepayment = activeTransactions(loanId).stream()
                    .filter(t -> Boolean.TRUE.equals(t.getType().getAccrual())).toList();
            assertTrue(sum(accrualsBeforeRepayment, GetLoansLoanIdTransactions::getInterestPortion).signum() > 0,
                    "Periodic accrual job should have accrued interest before the backdated repayment");

            // backdated repayment: reprocessing + schedule regeneration with interest recalculation, which reverses and
            // regenerates accruals
            makeRepaymentExpectingSuccess(loanId, 300.0, "01 February 2023");

            List<GetLoansLoanIdTransactions> transactions = activeTransactions(loanId);
            assertTrue(transactions.stream().anyMatch(
                    t -> Boolean.TRUE.equals(t.getType().getRepayment()) && BigDecimal.valueOf(300.0).compareTo(money(t.getAmount())) == 0),
                    "Backdated repayment is missing");
            verifyNoAccrualForDisbursementCharge(loanId);
            verifyEveryActiveAccrualHasMatchingChargeAllocation(loanId);
            verifyLedgerConsistentWithLoanTransactions(loanId, DISBURSEMENT_FEE);
        });
    }

    @Test
    public void undoDisbursal_disbursementCharge_periodicAccrual_reversesAllAndNetsToZero() {
        runAt(DISBURSEMENT_DATE, () -> {
            Long productId = createProduct(ACCRUAL_PERIODIC, 0.0);
            Long loanId = applyAndApproveLoanWithRecalculation(productId, 0.0);
            Long disbursementLoanChargeId = addDisbursementCharge(loanId);
            disburseLoan(loanId, BigDecimal.valueOf(PRINCIPAL), DISBURSEMENT_DATE);
            verifyRepaymentAtDisbursementAllocatesCharge(loanId, disbursementLoanChargeId);

            undoDisbursalExpectingSuccess(loanId);

            verifyUndoneLoanHasNoActiveTransactionsAndLedgerNetsToZero(loanId);
        });
    }

    @Test
    public void undoDisbursal_disbursementAndSpecifiedDueDateCharge_upfrontAccrual_reversesAllAndNetsToZero() {
        runAt(DISBURSEMENT_DATE, () -> {
            Long productId = createProduct(ACCRUAL_UPFRONT, 0.0);
            Long loanId = applyAndApproveLoanWithRecalculation(productId, 0.0);
            Long disbursementLoanChargeId = addDisbursementCharge(loanId);
            Long specifiedDueDateLoanChargeId = addSpecifiedDueDateCharge(loanId, "15 January 2023");
            disburseLoan(loanId, BigDecimal.valueOf(PRINCIPAL), DISBURSEMENT_DATE);

            verifyRepaymentAtDisbursementAllocatesCharge(loanId, disbursementLoanChargeId);
            // ordinary upfront accrual of the specified due date fee keeps its charge allocation
            GetLoansLoanIdTransactions upfrontFeeAccrual = activeTransactions(loanId).stream()
                    .filter(t -> Boolean.TRUE.equals(t.getType().getAccrual())
                            && BigDecimal.valueOf(SPECIFIED_DUE_DATE_FEE).compareTo(money(t.getFeeChargesPortion())) == 0)
                    .findFirst().orElse(null);
            assertNotNull(upfrontFeeAccrual, "Upfront accrual for the specified due date fee is missing");
            verifyChargeAllocation(loanId, upfrontFeeAccrual.getId(), specifiedDueDateLoanChargeId, SPECIFIED_DUE_DATE_FEE);

            undoDisbursalExpectingSuccess(loanId);

            verifyUndoneLoanHasNoActiveTransactionsAndLedgerNetsToZero(loanId);
        });
    }

    @Test
    public void specifiedDueDateFee_periodicAccrual_accrualKeepsChargeAllocation_andUndoDisbursalReversesCleanly() {
        runAt(DISBURSEMENT_DATE, () -> {
            Long productId = createProduct(ACCRUAL_PERIODIC, 0.0);
            Long loanId = applyAndApproveLoanWithRecalculation(productId, 0.0);
            Long specifiedDueDateLoanChargeId = addSpecifiedDueDateCharge(loanId, "15 January 2023");
            disburseLoan(loanId, BigDecimal.valueOf(PRINCIPAL), DISBURSEMENT_DATE);

            updateBusinessDate("20 January 2023");
            periodicAccrualAccountingHelper.runPeriodicAccrualAccounting("20 January 2023");

            List<GetLoansLoanIdTransactions> accruals = activeTransactions(loanId).stream()
                    .filter(t -> Boolean.TRUE.equals(t.getType().getAccrual())).toList();
            assertEquals(1, accruals.size(), "Expected exactly one periodic accrual for the specified due date fee: " + accruals);
            assertEquals(0, BigDecimal.valueOf(SPECIFIED_DUE_DATE_FEE).compareTo(money(accruals.get(0).getFeeChargesPortion())));
            verifyChargeAllocation(loanId, accruals.get(0).getId(), specifiedDueDateLoanChargeId, SPECIFIED_DUE_DATE_FEE);
            verifyJournalEntries(loanId, //
                    journalEntry(PRINCIPAL, loansReceivableAccount, "DEBIT"), //
                    journalEntry(PRINCIPAL, suspenseClearingAccount, "CREDIT"), //
                    journalEntry(SPECIFIED_DUE_DATE_FEE, interestFeeReceivableAccount, "DEBIT"), //
                    journalEntry(SPECIFIED_DUE_DATE_FEE, feeIncomeAccount, "CREDIT") //
            );

            undoDisbursalExpectingSuccess(loanId);

            verifyUndoneLoanHasNoActiveTransactionsAndLedgerNetsToZero(loanId);
        });
    }

    private Long createProduct(int accountingRule, double interestRatePerMonth) {
        PostLoanProductsRequest product = createOnePeriod30DaysLongNoInterestPeriodicAccrualProduct() //
                .numberOfRepayments(3) //
                .repaymentEvery(1) //
                .installmentAmountInMultiplesOf(null) //
                .repaymentFrequencyType(RepaymentFrequencyType.MONTHS.longValue()) //
                .interestType(InterestType.DECLINING_BALANCE) //
                .interestRatePerPeriod(interestRatePerMonth) //
                .interestRateFrequencyType(InterestRateFrequencyType.MONTHS) //
                .interestCalculationPeriodType(INTEREST_CALCULATION_PERIOD_DAILY) //
                .isInterestRecalculationEnabled(true) //
                .interestRecalculationCompoundingMethod(COMPOUNDING_METHOD_NONE) //
                .rescheduleStrategyMethod(RESCHEDULE_STRATEGY_REDUCE_EMI_AMOUNT) //
                .recalculationRestFrequencyType(RECALCULATION_FREQUENCY_DAILY) //
                .recalculationRestFrequencyInterval(1) //
                .allowPartialPeriodInterestCalcualtion(false) //
                .disallowExpectedDisbursements(false) //
                .allowApprovedDisbursedAmountsOverApplied(false) //
                .overAppliedNumber(null) //
                .overAppliedCalculationType(null) //
                .multiDisburseLoan(null) //
                .accountingRule(accountingRule);
        return loanProductHelper.createLoanProduct(product).getResourceId();
    }

    private Long applyAndApproveLoanWithRecalculation(Long productId, double interestRatePerMonth) {
        Long clientId = clientHelper.createClient(ClientHelper.defaultClientCreationRequest()).getClientId();
        PostLoansResponse loan = loanTransactionHelper.applyLoan(applyLoanRequest(clientId, productId, DISBURSEMENT_DATE, PRINCIPAL, 3) //
                .repaymentEvery(1) //
                .loanTermFrequency(3) //
                .repaymentFrequencyType(RepaymentFrequencyType.MONTHS) //
                .loanTermFrequencyType(RepaymentFrequencyType.MONTHS) //
                .interestType(InterestType.DECLINING_BALANCE) //
                .interestCalculationPeriodType(INTEREST_CALCULATION_PERIOD_DAILY) //
                .interestRatePerPeriod(BigDecimal.valueOf(interestRatePerMonth)));
        return loanTransactionHelper.approveLoan(loan.getResourceId(), approveLoanRequest(PRINCIPAL, DISBURSEMENT_DATE)).getLoanId();
    }

    private Long addDisbursementCharge(Long loanId) {
        Integer chargeId = ChargesHelper.createCharges(requestSpec, responseSpec,
                ChargesHelper.getLoanDisbursementJSON(ChargesHelper.CHARGE_CALCULATION_TYPE_FLAT, String.valueOf(DISBURSEMENT_FEE)));
        assertNotNull(chargeId);
        Integer loanChargeId = loanTransactionHelper.addChargesForLoan(loanId.intValue(),
                LoanTransactionHelper.getDisbursementChargesForLoanAsJSON(String.valueOf(chargeId), String.valueOf(DISBURSEMENT_FEE)));
        assertNotNull(loanChargeId);
        return loanChargeId.longValue();
    }

    private Long addSpecifiedDueDateCharge(Long loanId, String dueDate) {
        Integer chargeId = ChargesHelper.createCharges(requestSpec, responseSpec, ChargesHelper
                .getLoanSpecifiedDueDateJSON(ChargesHelper.CHARGE_CALCULATION_TYPE_FLAT, String.valueOf(SPECIFIED_DUE_DATE_FEE), false));
        assertNotNull(chargeId);
        Integer loanChargeId = loanTransactionHelper.addChargesForLoan(loanId.intValue(), LoanTransactionHelper
                .getSpecifiedDueDateChargesForLoanAsJSON(String.valueOf(chargeId), dueDate, String.valueOf(SPECIFIED_DUE_DATE_FEE)));
        assertNotNull(loanChargeId);
        return loanChargeId.longValue();
    }

    private void makeRepaymentExpectingSuccess(Long loanId, double amount, String date) {
        Map<String, Object> body = new HashMap<>();
        body.put("transactionDate", date);
        body.put("transactionAmount", amount);
        body.put("dateFormat", DATETIME_PATTERN);
        body.put("locale", "en");
        postExpectingSuccess("/fineract-provider/api/v1/loans/" + loanId + "/transactions?command=repayment&" + Utils.TENANT_IDENTIFIER,
                new Gson().toJson(body), "repayment of " + amount + " on " + date);
    }

    private void undoDisbursalExpectingSuccess(Long loanId) {
        postExpectingSuccess("/fineract-provider/api/v1/loans/" + loanId + "?command=undodisbursal&" + Utils.TENANT_IDENTIFIER,
                "{\"note\":\"SSP-44 undo disbursal\"}", "undo disbursal");
    }

    private void postExpectingSuccess(String url, String json, String operation) {
        Response response = RestAssured.given().spec(requestSpec).body(json).when().post(url).andReturn();
        assertEquals(200, response.getStatusCode(),
                "Loan " + operation + " failed with HTTP " + response.getStatusCode() + ": " + response.getBody().asString());
    }

    private List<GetLoansLoanIdTransactions> activeTransactions(Long loanId) {
        GetLoansLoanIdResponse loanDetails = loanTransactionHelper.getLoan(requestSpec, responseSpec, loanId.intValue());
        return loanDetails.getTransactions() == null ? List.of() : loanDetails.getTransactions();
    }

    private void verifyRepaymentAtDisbursementAllocatesCharge(Long loanId, Long disbursementLoanChargeId) {
        List<GetLoansLoanIdTransactions> repaymentsAtDisbursement = activeTransactions(loanId).stream()
                .filter(t -> Boolean.TRUE.equals(t.getType().getRepaymentAtDisbursement())).toList();
        assertEquals(1, repaymentsAtDisbursement.size(), "Expected one repayment at disbursement transaction");
        GetLoansLoanIdTransactions repaymentAtDisbursement = repaymentsAtDisbursement.get(0);
        assertEquals(0, BigDecimal.valueOf(DISBURSEMENT_FEE).compareTo(money(repaymentAtDisbursement.getAmount())));
        assertEquals(0, BigDecimal.valueOf(DISBURSEMENT_FEE).compareTo(money(repaymentAtDisbursement.getFeeChargesPortion())));
        verifyChargeAllocation(loanId, repaymentAtDisbursement.getId(), disbursementLoanChargeId, DISBURSEMENT_FEE);
    }

    private void verifyChargeAllocation(Long loanId, Long transactionId, Long loanChargeId, double expectedAmount) {
        Set<GetLoansLoanIdLoanChargePaidByData> paidBy = loanTransactionHelper.getLoanTransactionDetails(loanId, transactionId)
                .getLoanChargePaidByList();
        assertNotNull(paidBy, "Transaction " + transactionId + " has no charge allocation");
        assertEquals(1, paidBy.size(), "Unexpected charge allocation for transaction " + transactionId + ": " + paidBy);
        GetLoansLoanIdLoanChargePaidByData allocation = paidBy.iterator().next();
        assertEquals(loanChargeId, allocation.getChargeId());
        assertEquals(0, BigDecimal.valueOf(expectedAmount).compareTo(money(allocation.getAmount())));
    }

    private void verifyNoAccrualForDisbursementCharge(Long loanId) {
        List<GetLoansLoanIdTransactions> feeAccrualsOnDisbursementDate = activeTransactions(loanId).stream()
                .filter(t -> Boolean.TRUE.equals(t.getType().getAccrual()) && money(t.getFeeChargesPortion()).signum() > 0
                        && t.getDate() != null && t.getDate().equals(LocalDate.parse(DISBURSEMENT_DATE, dateTimeFormatter)))
                .toList();
        String details = feeAccrualsOnDisbursementDate.stream()
                .map(t -> "id=" + t.getId() + " amount=" + t.getAmount() + " fee=" + t.getFeeChargesPortion() + " chargePaidBy="
                        + loanTransactionHelper.getLoanTransactionDetails(loanId, t.getId()).getLoanChargePaidByList())
                .collect(Collectors.joining("; "));
        assertTrue(feeAccrualsOnDisbursementDate.isEmpty(),
                "No accrual transaction must be created for a disbursement charge (it is recognised by the repayment at disbursement): "
                        + details);
    }

    private void verifyEveryActiveAccrualHasMatchingChargeAllocation(Long loanId) {
        for (GetLoansLoanIdTransactions accrual : activeTransactions(loanId).stream()
                .filter(t -> Boolean.TRUE.equals(t.getType().getAccrual())).toList()) {
            BigDecimal charges = money(accrual.getFeeChargesPortion()).add(money(accrual.getPenaltyChargesPortion()));
            Set<GetLoansLoanIdLoanChargePaidByData> paidBy = loanTransactionHelper.getLoanTransactionDetails(loanId, accrual.getId())
                    .getLoanChargePaidByList();
            BigDecimal allocated = paidBy == null ? BigDecimal.ZERO
                    : paidBy.stream().map(p -> money(p.getAmount())).reduce(BigDecimal.ZERO, BigDecimal::add);
            assertEquals(0, charges.compareTo(allocated),
                    "Accrual " + accrual.getId() + " charge portion " + charges + " does not match its charge allocation " + allocated);
        }
    }

    /**
     * Cross-checks the general ledger against the loan's active transactions: income, receivable and loan portfolio
     * balances must be explained exactly by the non-reversed accruals and repayments (i.e. every reversal posted its
     * mirror entries and nothing was recognised twice).
     */
    private void verifyLedgerConsistentWithLoanTransactions(Long loanId, double disbursementFeeIncome) {
        List<GetLoansLoanIdTransactions> transactions = activeTransactions(loanId);
        List<GetLoansLoanIdTransactions> accruals = transactions.stream().filter(t -> Boolean.TRUE.equals(t.getType().getAccrual()))
                .toList();
        List<GetLoansLoanIdTransactions> repayments = transactions.stream().filter(t -> Boolean.TRUE.equals(t.getType().getRepayment()))
                .toList();
        BigDecimal accruedInterest = sum(accruals, GetLoansLoanIdTransactions::getInterestPortion);
        BigDecimal accruedCharges = sum(accruals, GetLoansLoanIdTransactions::getFeeChargesPortion)
                .add(sum(accruals, GetLoansLoanIdTransactions::getPenaltyChargesPortion));
        BigDecimal repaidIncome = sum(repayments, GetLoansLoanIdTransactions::getInterestPortion)
                .add(sum(repayments, GetLoansLoanIdTransactions::getFeeChargesPortion))
                .add(sum(repayments, GetLoansLoanIdTransactions::getPenaltyChargesPortion));
        BigDecimal repaidPrincipal = sum(repayments, GetLoansLoanIdTransactions::getPrincipalPortion);

        Map<Long, BigDecimal> debitMinusCredit = debitMinusCreditByAccount(loanId);
        assertEquals(0, sumOfAllAccounts(debitMinusCredit).signum(), "Journal entries are not balanced: " + debitMinusCredit);
        assertMoney(accruedInterest.negate(), net(debitMinusCredit, interestIncomeAccount), "interest income");
        assertMoney(BigDecimal.valueOf(disbursementFeeIncome).add(accruedCharges).negate(), net(debitMinusCredit, feeIncomeAccount),
                "fee and penalty income");
        assertMoney(accruedInterest.add(accruedCharges).subtract(repaidIncome), net(debitMinusCredit, interestFeeReceivableAccount),
                "interest/fee/penalty receivable");
        assertMoney(BigDecimal.valueOf(PRINCIPAL).subtract(repaidPrincipal), net(debitMinusCredit, loansReceivableAccount),
                "loan portfolio");
    }

    private void verifyUndoneLoanHasNoActiveTransactionsAndLedgerNetsToZero(Long loanId) {
        GetLoansLoanIdResponse loanDetails = loanTransactionHelper.getLoan(requestSpec, responseSpec, loanId.intValue());
        assertTrue(loanDetails.getTransactions() == null || loanDetails.getTransactions().isEmpty(),
                "No active transaction is expected after undo disbursal: " + loanDetails.getTransactions());
        assertEquals(Integer.valueOf(200), loanDetails.getStatus().getId(), "Loan should be back in approved status");
        Map<Long, BigDecimal> debitMinusCredit = debitMinusCreditByAccount(loanId);
        assertFalse(debitMinusCredit.isEmpty(), "Disbursement journal entries are expected");
        debitMinusCredit.forEach((account, net) -> assertEquals(0, net.signum(),
                "GL account " + account + " does not net to zero after undo disbursal: " + debitMinusCredit));
    }

    private Map<Long, BigDecimal> debitMinusCreditByAccount(Long loanId) {
        GetJournalEntriesTransactionIdResponse journalEntries = journalEntryHelper.getJournalEntriesForLoan(loanId);
        Map<Long, BigDecimal> result = new HashMap<>();
        for (JournalEntryTransactionItem item : journalEntries.getPageItems()) {
            BigDecimal amount = money(item.getAmount());
            String type = item.getEntryType().getValue();
            result.merge(item.getGlAccountId(), "DEBIT".equals(type) ? amount : amount.negate(), BigDecimal::add);
        }
        return result;
    }

    private static BigDecimal net(Map<Long, BigDecimal> debitMinusCredit, Account account) {
        return debitMinusCredit.getOrDefault(account.getAccountID().longValue(), BigDecimal.ZERO);
    }

    private static BigDecimal sumOfAllAccounts(Map<Long, BigDecimal> debitMinusCredit) {
        return debitMinusCredit.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static void assertMoney(BigDecimal expected, BigDecimal actual, String what) {
        assertEquals(expected.setScale(2, RoundingMode.HALF_UP), actual.setScale(2, RoundingMode.HALF_UP),
                "Unexpected GL balance for " + what);
    }

    private static BigDecimal sum(List<GetLoansLoanIdTransactions> transactions, Function<GetLoansLoanIdTransactions, Double> portion) {
        return transactions.stream().map(t -> money(portion.apply(t))).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static BigDecimal money(Double value) {
        return value == null ? BigDecimal.ZERO : BigDecimal.valueOf(value);
    }
}
