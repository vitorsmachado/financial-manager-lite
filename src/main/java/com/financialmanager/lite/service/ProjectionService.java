package com.financialmanager.lite.service;

import com.financialmanager.lite.model.*;
import com.financialmanager.lite.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.*;

@Service
@RequiredArgsConstructor
public class ProjectionService {

    private final AccountRepository accountRepository;
    private final CreditCardRepository creditCardRepository;
    private final EntryRepository entryRepository;
    private final EntryInstallmentRepository installmentRepository;
    private final EntryService entryService;

    // ── Records ──────────────────────────────────────────────────────────────

    public record CashFlowEvent(
            int day, String description, String type, BigDecimal amount,
            String originLabel, String badgeClass, BigDecimal runningBalance) {}

    public record DailyBreakdown(
            int day, BigDecimal openingBalance,
            List<CashFlowEvent> events, BigDecimal closingBalance) {}

    public record DayFlow(
            LocalDate date, boolean isToday, boolean isPast,
            BigDecimal openingBalance, List<CashFlowEvent> events, BigDecimal closingBalance) {}

    public record MonthProjection(
            YearMonth month, BigDecimal openingBalance,
            BigDecimal recurringIncome, BigDecimal receivableIncome, BigDecimal simpleIncome,
            BigDecimal recurringExpenses, BigDecimal debtInstallments, BigDecimal simpleExpenses,
            BigDecimal cardBills, BigDecimal cardBillsRecurring, BigDecimal closingBalance,
            List<CashFlowEvent> events, List<DailyBreakdown> dailyBreakdown) {
        public BigDecimal netChange() {
            return recurringIncome.add(receivableIncome).add(simpleIncome)
                    .subtract(recurringExpenses).subtract(debtInstallments)
                    .subtract(simpleExpenses).subtract(cardBills);
        }
        public BigDecimal totalIncome()   { return recurringIncome.add(receivableIncome).add(simpleIncome); }
        public BigDecimal totalExpenses() { return recurringExpenses.add(debtInstallments).add(simpleExpenses).add(cardBills); }
    }

    public record ProjectionData(
            BigDecimal currentBalance,
            List<MonthProjection> projections,
            MonthProjection selected,
            List<DayFlow> currentMonthFlow,
            YearMonth currentMonth,
            int monthsBefore,
            int monthsAfter) {}

    /** Item a vencer: origin é Agendada, Recorrente, Parcela, A receber ou Fatura. */
    public record UpcomingItem(
            LocalDate date, String description, String type, BigDecimal amount,
            String origin, String link, boolean overdue) {}

    public record Upcoming(List<UpcomingItem> items, int days) {
        public BigDecimal income()  { return sum("INCOME"); }
        public BigDecimal expense() { return sum("EXPENSE"); }
        public BigDecimal net()     { return income().subtract(expense()); }
        private BigDecimal sum(String type) {
            return items.stream().filter(i -> type.equals(i.type()))
                    .map(UpcomingItem::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        }
    }

    // ── Próximos dias ─────────────────────────────────────────────────────────

    /**
     * Tudo o que entra ou sai nos próximos {@code days} dias, item a item, mais o que venceu
     * neste mês e segue em aberto. Parcelas e recorrentes de cartão entram só pela fatura.
     */
    public Upcoming upcoming(User user, int days) {
        LocalDate today = LocalDate.now();
        LocalDate end   = today.plusDays(days);
        YearMonth current = YearMonth.now();
        LocalDate monthStart = current.atDay(1);
        int monthsAhead = (int) java.time.temporal.ChronoUnit.MONTHS.between(current, YearMonth.from(end)) + 1;
        List<UpcomingItem> items = new ArrayList<>();

        // Agendadas
        for (Entry e : entryRepository.findPendingSimpleByUser(user)) {
            LocalDate d = e.getEntryDate();
            if (d == null || d.isAfter(end)) continue;
            items.add(new UpcomingItem(d, e.getDescription(), e.getType(), e.getAmount(),
                    "Agendada", null, d.isBefore(today)));
        }

        // Faturas (com recorrentes e parcelas do cartão)
        List<CreditCard> cards = creditCardRepository.findByUserAndActiveTrue(user);
        Map<Long, List<Entry>> cardEntries = entryRepository.findSimpleOnCardsByUser(user).stream()
                .collect(java.util.stream.Collectors.groupingBy(e -> e.getCreditCard().getId()));
        Map<Long, Map<YearMonth, BigDecimal>> bills = new HashMap<>();
        for (CreditCard card : cards) {
            bills.put(card.getId(), allocateCardBills(card, cardEntries.getOrDefault(card.getId(), List.of()), today));
        }
        List<Entry> recurring = entryRepository.findRecurringActiveByUser(user);
        addRecurringToCardBills(recurring.stream().filter(e -> isCardRecurring(e, bills)).toList(),
                bills, current, monthsAhead, today);

        List<EntryInstallment> installments = installmentRepository.findUnconfirmedDueInRange(
                user, monthStart.minusMonths(1), current.plusMonths(monthsAhead + 1).atEndOfMonth());
        for (EntryInstallment inst : installments) {
            Entry e = inst.getEntry();
            if (e.getCreditCard() == null || !"PAYABLE".equals(e.getDirection())) continue;
            Map<YearMonth, BigDecimal> cardBills = bills.get(e.getCreditCard().getId());
            if (cardBills != null) {
                cardBills.merge(billingMonthFor(e.getCreditCard(), inst.getDueDate()), inst.getAmount(), BigDecimal::add);
            }
        }

        for (CreditCard card : cards) {
            YearMonth currentClosing = card.closingMonthFor(today);
            for (int i = 0; i <= monthsAhead; i++) {
                YearMonth ym = current.plusMonths(i);
                LocalDate due = ym.atDay(Math.min(card.getDueDay(), ym.lengthOfMonth()));
                BigDecimal amount = bills.get(card.getId()).getOrDefault(ym, BigDecimal.ZERO);
                if (due.isAfter(end) || amount.compareTo(BigDecimal.ZERO) <= 0) continue;
                YearMonth closing = card.getDueDay() > card.getClosingDay() ? ym : ym.minusMonths(1);
                long offset = java.time.temporal.ChronoUnit.MONTHS.between(currentClosing, closing);
                items.add(new UpcomingItem(due, "Fatura " + card.getName(), "EXPENSE", amount, "Fatura",
                        "/movimentacoes?tab=fatura&cardId=" + card.getId() + "&monthOffset=" + offset,
                        due.isBefore(today)));
            }
        }

        // Parcelas fora do cartão (a pagar e a receber)
        for (EntryInstallment inst : installments) {
            Entry e = inst.getEntry();
            LocalDate d = inst.getDueDate();
            if (d == null || d.isBefore(monthStart) || d.isAfter(end)) continue;
            boolean receivable = "RECEIVABLE".equals(e.getDirection());
            if (!receivable && e.getCreditCard() != null) continue;
            String desc = e.getDescription() + " (" + inst.getInstallmentNumber() + "/" + e.getTotalInstallments() + ")";
            items.add(receivable
                    ? new UpcomingItem(d, desc, "INCOME", inst.getAmount(), "A receber", "/movimentacoes?tab=medevem", d.isBefore(today))
                    : new UpcomingItem(d, desc, "EXPENSE", inst.getAmount(), "Parcela", "/movimentacoes?tab=parcelas", d.isBefore(today)));
        }

        // Recorrentes ainda não lançadas (as de cartão já estão na fatura)
        for (Entry rec : recurring) {
            if (isCardRecurring(rec, bills)) continue;
            for (int i = 0; i <= monthsAhead; i++) {
                YearMonth ym = current.plusMonths(i);
                if (!entryService.appliesThisMonth(rec, ym) || ym.toString().equals(rec.getLastAppliedMonth())) continue;
                LocalDate d = ym.atDay(Math.min(dayOf(rec), ym.lengthOfMonth()));
                if (d.isBefore(today) || d.isAfter(end)) continue;
                items.add(new UpcomingItem(d, rec.getDescription(), rec.getType(), rec.getAmount(),
                        "Recorrente", "/movimentacoes?tab=recorrentes", false));
            }
        }

        items.sort(Comparator.comparing(UpcomingItem::date).thenComparing(UpcomingItem::description));
        return new Upcoming(items, days);
    }

    // ── Main entry point ──────────────────────────────────────────────────────

    public ProjectionData compute(User user, String month, int monthsBefore, int monthsAfter) {
        BigDecimal currentBalance    = accountRepository.sumBalanceByUser(user);
        List<Entry> recurring        = entryRepository.findRecurringActiveByUser(user);
        List<Entry> futureSimple     = entryRepository.findPendingSimpleByUser(user);

        List<CreditCard> cardsWithBalance = creditCardRepository.findByUserAndActiveTrue(user);
        Map<CreditCard, LocalDate> cardDueDates = new LinkedHashMap<>();
        for (CreditCard card : cardsWithBalance) {
            cardDueDates.put(card, cardNextDueDate(card));
        }

        YearMonth currentMonth = YearMonth.now();
        LocalDate today        = LocalDate.now();
        LocalDate endOfMonth   = currentMonth.atEndOfMonth();

        Map<Long, List<Entry>> cardEntries = entryRepository.findSimpleOnCardsByUser(user).stream()
                .collect(java.util.stream.Collectors.groupingBy(e -> e.getCreditCard().getId()));
        Map<Long, Map<YearMonth, BigDecimal>> cardBillsByMonth = new HashMap<>();
        for (CreditCard card : cardsWithBalance) {
            cardBillsByMonth.put(card.getId(),
                    allocateCardBills(card, cardEntries.getOrDefault(card.getId(), List.of()), today));
        }

        // Recorrente de cartão sai do saldo na fatura, não no dia da cobrança
        List<Entry> cardRecurring = recurring.stream()
                .filter(e -> isCardRecurring(e, cardBillsByMonth)).toList();
        List<Entry> accountRecurring = recurring.stream()
                .filter(e -> !isCardRecurring(e, cardBillsByMonth)).toList();
        Map<YearMonth, BigDecimal> recurringInCardBills =
                addRecurringToCardBills(cardRecurring, cardBillsByMonth, currentMonth, monthsAfter, today);

        List<Entry> recurringForNow = accountRecurring.stream()
                .filter(e -> entryService.appliesThisMonth(e, currentMonth))
                .filter(e -> !currentMonth.toString().equals(e.getLastAppliedMonth()))
                .toList();

        LocalDate startOfMonth = currentMonth.atDay(1);
        List<EntryInstallment> installmentsDue =
                installmentRepository.findUnconfirmedDueInRange(user, startOfMonth, endOfMonth);

        List<EntryInstallment> ccCarryOver = installmentsDue.stream()
                .filter(inst -> inst.getDueDate() != null
                        && inst.getEntry().getCreditCard() != null
                        && "PAYABLE".equals(inst.getEntry().getDirection())
                        && !billingMonthFor(inst.getEntry().getCreditCard(), inst.getDueDate()).equals(currentMonth))
                .toList();

        List<EntryInstallment> installmentsForCurrentFlow = installmentsDue.stream()
                .filter(inst -> {
                    if (inst.getDueDate() == null) return false;
                    Entry e = inst.getEntry();
                    if (e.getCreditCard() != null && "PAYABLE".equals(e.getDirection()))
                        return billingMonthFor(e.getCreditCard(), inst.getDueDate()).equals(currentMonth);
                    return true;
                })
                .toList();

        List<Entry> simpleForNow = futureSimple.stream()
                .filter(e -> e.getEntryDate() != null
                        && YearMonth.from(e.getEntryDate()).equals(currentMonth))
                .toList();

        List<DayFlow> currentMonthFlow = buildCurrentMonthDailyFlow(
                currentBalance, today, currentMonth,
                recurringForNow, installmentsForCurrentFlow,
                cardsWithBalance, cardDueDates, cardBillsByMonth, simpleForNow);

        // ── Current month projection ─────────────────────────────────────────
        BigDecimal curRecIncome  = BigDecimal.ZERO;
        BigDecimal curRecExpense = BigDecimal.ZERO;
        for (Entry e : recurringForNow) {
            if ("INCOME".equals(e.getType())) curRecIncome  = curRecIncome.add(e.getAmount());
            else                              curRecExpense = curRecExpense.add(e.getAmount());
        }
        BigDecimal curReceivable    = BigDecimal.ZERO;
        BigDecimal curDebtInsts     = BigDecimal.ZERO;
        BigDecimal curCardBills     = BigDecimal.ZERO;
        BigDecimal overdueCardBills = BigDecimal.ZERO;
        for (EntryInstallment inst : installmentsDue) {
            Entry ie = inst.getEntry();
            if ("RECEIVABLE".equals(ie.getDirection()))
                curReceivable = curReceivable.add(inst.getAmount());
            else if (ie.getCreditCard() == null)
                curDebtInsts  = curDebtInsts.add(inst.getAmount());
            else if (inst.getDueDate() != null
                    && billingMonthFor(ie.getCreditCard(), inst.getDueDate()).equals(currentMonth))
                curCardBills  = curCardBills.add(inst.getAmount());
        }
        for (CreditCard card : cardsWithBalance) {
            LocalDate due = cardDueDates.get(card);
            if (due != null && YearMonth.from(due).equals(currentMonth)) {
                BigDecimal bill = cardBillsByMonth.get(card.getId()).getOrDefault(currentMonth, BigDecimal.ZERO);
                curCardBills = curCardBills.add(bill);
                if (due.isBefore(today)) overdueCardBills = overdueCardBills.add(bill);
            }
        }
        BigDecimal curSimpleIncome  = BigDecimal.ZERO;
        BigDecimal curSimpleExpense = BigDecimal.ZERO;
        for (Entry e : simpleForNow) {
            if ("INCOME".equals(e.getType())) curSimpleIncome  = curSimpleIncome.add(e.getAmount());
            else                              curSimpleExpense = curSimpleExpense.add(e.getAmount());
        }

        BigDecimal currentProjectedClosing = currentMonthFlow.isEmpty() ? currentBalance :
                currentMonthFlow.get(currentMonthFlow.size() - 1).closingBalance();
        currentProjectedClosing = currentProjectedClosing.subtract(overdueCardBills);

        List<CashFlowEvent> curEvents = currentMonthFlow.stream()
                .flatMap(df -> df.events().stream()).toList();
        List<DailyBreakdown> curDaily = currentMonthFlow.stream()
                .filter(df -> !df.events().isEmpty())
                .map(df -> new DailyBreakdown(df.date().getDayOfMonth(),
                        df.openingBalance(), df.events(), df.closingBalance()))
                .toList();
        MonthProjection currentMonthProjection = new MonthProjection(
                currentMonth, currentBalance,
                curRecIncome, curReceivable, curSimpleIncome,
                curRecExpense, curDebtInsts, curSimpleExpense,
                curCardBills, recurringInCardBills.getOrDefault(currentMonth, BigDecimal.ZERO),
                currentProjectedClosing, curEvents, curDaily);

        // ── Future projections ────────────────────────────────────────────────
        YearMonth now = YearMonth.now();
        List<EntryInstallment> futureInstallments =
                installmentRepository.findUnconfirmedDueAfter(user, today);

        List<EntryInstallment> allFutureInstallments = new ArrayList<>(futureInstallments);
        allFutureInstallments.addAll(ccCarryOver);

        List<MonthProjection> futureProjections = new ArrayList<>();
        BigDecimal balance = currentProjectedClosing;

        for (int i = 1; i <= monthsAfter; i++) {
            YearMonth ym = now.plusMonths(i);

            List<Entry> incomeItems = recurring.stream()
                    .filter(e -> "INCOME".equals(e.getType()) && entryService.appliesThisMonth(e, ym)).toList();
            BigDecimal recurringIncome = sumEntries(incomeItems);

            List<Entry> expenseItems = accountRecurring.stream()
                    .filter(e -> "EXPENSE".equals(e.getType()) && entryService.appliesThisMonth(e, ym)).toList();
            BigDecimal recurringExpenses = sumEntries(expenseItems);

            List<EntryInstallment> dueThisMonth = allFutureInstallments.stream()
                    .filter(inst -> inst.getDueDate() != null)
                    .filter(inst -> {
                        Entry e = inst.getEntry();
                        if (e.getCreditCard() != null && "PAYABLE".equals(e.getDirection()))
                            return billingMonthFor(e.getCreditCard(), inst.getDueDate()).equals(ym);
                        return YearMonth.from(inst.getDueDate()).equals(ym);
                    })
                    .toList();

            List<EntryInstallment> receivableInsts = dueThisMonth.stream()
                    .filter(inst -> "RECEIVABLE".equals(inst.getEntry().getDirection()))
                    .toList();
            BigDecimal receivableIncome = receivableInsts.stream()
                    .map(EntryInstallment::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);

            List<EntryInstallment> payableInsts = dueThisMonth.stream()
                    .filter(inst -> "PAYABLE".equals(inst.getEntry().getDirection())
                            && inst.getEntry().getCreditCard() == null)
                    .toList();
            BigDecimal debtInstallments = payableInsts.stream()
                    .map(EntryInstallment::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);

            List<EntryInstallment> cardPayableInsts = dueThisMonth.stream()
                    .filter(inst -> "PAYABLE".equals(inst.getEntry().getDirection())
                            && inst.getEntry().getCreditCard() != null)
                    .toList();

            List<Entry> simpleIncomeItems = futureSimple.stream()
                    .filter(e -> "INCOME".equals(e.getType()) && e.getEntryDate() != null
                            && YearMonth.from(e.getEntryDate()).equals(ym)).toList();
            BigDecimal simpleIncome = sumEntries(simpleIncomeItems);

            List<Entry> simpleExpenseItems = futureSimple.stream()
                    .filter(e -> "EXPENSE".equals(e.getType()) && e.getEntryDate() != null
                            && YearMonth.from(e.getEntryDate()).equals(ym)).toList();
            BigDecimal simpleExpenses = sumEntries(simpleExpenseItems);

            Map<Long, BigDecimal> cardTotalsYm  = new LinkedHashMap<>();
            Map<Long, Integer>    cardDueDaysYm = new LinkedHashMap<>();
            Map<Long, String>     cardNamesYm   = new LinkedHashMap<>();

            for (CreditCard card : cardsWithBalance) {
                BigDecimal bill = cardBillsByMonth.get(card.getId()).get(ym);
                if (bill != null) {
                    cardTotalsYm.put(card.getId(), bill);
                    cardDueDaysYm.put(card.getId(), Math.min(card.getDueDay(), ym.lengthOfMonth()));
                    cardNamesYm.put(card.getId(), card.getName());
                }
            }
            for (EntryInstallment inst : cardPayableInsts) {
                CreditCard instCard = inst.getEntry().getCreditCard();
                int dueDay = Math.min(instCard.getDueDay(), ym.lengthOfMonth());
                cardTotalsYm.merge(instCard.getId(), inst.getAmount(), BigDecimal::add);
                cardDueDaysYm.putIfAbsent(instCard.getId(), dueDay);
                cardNamesYm.putIfAbsent(instCard.getId(), instCard.getName());
            }

            List<CashFlowEvent> cardBillEvents = new ArrayList<>();
            BigDecimal cardBills = BigDecimal.ZERO;
            for (Long cardId : cardTotalsYm.keySet()) {
                BigDecimal total = cardTotalsYm.get(cardId);
                cardBills = cardBills.add(total);
                cardBillEvents.add(new CashFlowEvent(cardDueDaysYm.get(cardId),
                        "Fatura: " + cardNamesYm.get(cardId), "EXPENSE", total,
                        "Fatura", "bg-primary", null));
            }

            BigDecimal opening = balance;
            balance = opening.add(recurringIncome).add(receivableIncome).add(simpleIncome)
                             .subtract(recurringExpenses).subtract(debtInstallments)
                             .subtract(simpleExpenses).subtract(cardBills);

            List<CashFlowEvent> events = buildEvents(opening, incomeItems, expenseItems,
                    receivableInsts, payableInsts, simpleIncomeItems, simpleExpenseItems, cardBillEvents);
            List<DailyBreakdown> daily = buildDailyBreakdown(opening, events);

            futureProjections.add(new MonthProjection(ym, opening,
                    recurringIncome, receivableIncome, simpleIncome,
                    recurringExpenses, debtInstallments, simpleExpenses,
                    cardBills, recurringInCardBills.getOrDefault(ym, BigDecimal.ZERO), balance, events, daily));
        }

        // ── Past projections ──────────────────────────────────────────────────
        List<MonthProjection> pastProjections = new ArrayList<>();
        BigDecimal pastClosing = currentBalance;

        for (int i = 1; i <= monthsBefore; i++) {
            YearMonth ym = now.minusMonths(i);

            List<Entry> incomeItems = recurring.stream()
                    .filter(e -> "INCOME".equals(e.getType()) && entryService.appliesThisMonth(e, ym)).toList();
            BigDecimal recurringIncome = sumEntries(incomeItems);

            List<Entry> expenseItems = recurring.stream()
                    .filter(e -> "EXPENSE".equals(e.getType()) && entryService.appliesThisMonth(e, ym)).toList();
            BigDecimal recurringExpenses = sumEntries(expenseItems);

            BigDecimal closing = pastClosing;
            BigDecimal opening = closing.subtract(recurringIncome).add(recurringExpenses);
            pastClosing = opening;

            List<CashFlowEvent> events = buildEvents(opening, incomeItems, expenseItems,
                    List.of(), List.of(), List.of(), List.of(), List.of());
            List<DailyBreakdown> daily = buildDailyBreakdown(opening, events);

            pastProjections.add(0, new MonthProjection(ym, opening,
                    recurringIncome, BigDecimal.ZERO, BigDecimal.ZERO,
                    recurringExpenses, BigDecimal.ZERO, BigDecimal.ZERO,
                    BigDecimal.ZERO, BigDecimal.ZERO, closing, events, daily));
        }

        List<MonthProjection> projections = new ArrayList<>();
        projections.addAll(pastProjections);
        projections.add(currentMonthProjection);
        projections.addAll(futureProjections);

        YearMonth selectedMonth = (month != null && !month.isBlank()) ? YearMonth.parse(month) : null;
        MonthProjection selected = selectedMonth == null ? null :
                projections.stream().filter(p -> p.month().equals(selectedMonth)).findFirst().orElse(null);

        return new ProjectionData(currentBalance, projections, selected,
                currentMonthFlow, currentMonth, monthsBefore, monthsAfter);
    }

    // ── Daily flow builder ────────────────────────────────────────────────────

    private List<DayFlow> buildCurrentMonthDailyFlow(
            BigDecimal startBalance, LocalDate today, YearMonth ym,
            List<Entry> recurring, List<EntryInstallment> installmentsDue,
            List<CreditCard> cards, Map<CreditCard, LocalDate> cardDueDates,
            Map<Long, Map<YearMonth, BigDecimal>> cardBillsByMonth,
            List<Entry> simpleEntries) {

        Map<Integer, List<CashFlowEvent>> byDay = new TreeMap<>();

        for (Entry e : recurring) {
            int day = e.getDayOfMonth() != null
                    ? Math.min(e.getDayOfMonth(), ym.lengthOfMonth()) : 1;
            String badge = "INCOME".equals(e.getType()) ? "bg-success" : "bg-secondary";
            byDay.computeIfAbsent(day, k -> new ArrayList<>())
                    .add(new CashFlowEvent(day, e.getDescription(), e.getType(),
                            e.getAmount(), "Recorrente", badge, null));
        }

        Map<Long, BigDecimal> cardInstTotals     = new LinkedHashMap<>();
        Map<String, BigDecimal> payableByAcct    = new LinkedHashMap<>();
        Map<String, String>     payableAcctNames = new LinkedHashMap<>();
        Map<String, Integer>    payableAcctDays  = new LinkedHashMap<>();
        Map<String, BigDecimal> receivableByAcct    = new LinkedHashMap<>();
        Map<String, String>     receivableAcctNames = new LinkedHashMap<>();
        Map<String, Integer>    receivableAcctDays  = new LinkedHashMap<>();

        for (EntryInstallment inst : installmentsDue) {
            if (inst.getDueDate() == null) continue;
            Entry e = inst.getEntry();
            int day = inst.getDueDate().getDayOfMonth();
            if (e.getCreditCard() != null && "PAYABLE".equals(e.getDirection())) {
                cardInstTotals.merge(e.getCreditCard().getId(), inst.getAmount(), BigDecimal::add);
            } else if ("PAYABLE".equals(e.getDirection())) {
                String key = (e.getAccount() != null ? e.getAccount().getId() : "0") + ":" + day;
                payableByAcct.merge(key, inst.getAmount(), BigDecimal::add);
                payableAcctNames.putIfAbsent(key, e.getAccount() != null ? e.getAccount().getName() : null);
                payableAcctDays.putIfAbsent(key, day);
            } else {
                String key = (e.getAccount() != null ? e.getAccount().getId() : "0") + ":" + day;
                receivableByAcct.merge(key, inst.getAmount(), BigDecimal::add);
                receivableAcctNames.putIfAbsent(key, e.getAccount() != null ? e.getAccount().getName() : null);
                receivableAcctDays.putIfAbsent(key, day);
            }
        }

        for (Map.Entry<String, BigDecimal> me : payableByAcct.entrySet()) {
            int day = payableAcctDays.get(me.getKey());
            String acctName = payableAcctNames.get(me.getKey());
            String desc = acctName != null ? "Parcelas — " + acctName : "Parcelas";
            byDay.computeIfAbsent(day, k -> new ArrayList<>())
                    .add(new CashFlowEvent(day, desc, "EXPENSE", me.getValue(), "Parcela", "bg-danger", null));
        }

        for (Map.Entry<String, BigDecimal> me : receivableByAcct.entrySet()) {
            int day = receivableAcctDays.get(me.getKey());
            String acctName = receivableAcctNames.get(me.getKey());
            String desc = acctName != null ? "Recebíveis — " + acctName : "A Receber";
            byDay.computeIfAbsent(day, k -> new ArrayList<>())
                    .add(new CashFlowEvent(day, desc, "INCOME", me.getValue(), "A Receber", "bg-success", null));
        }

        for (CreditCard card : cards) {
            LocalDate due = cardDueDates.get(card);
            if (due == null || !YearMonth.from(due).equals(ym)) continue;
            BigDecimal cardInstExtra = cardInstTotals.getOrDefault(card.getId(), BigDecimal.ZERO);
            int day = due.getDayOfMonth();
            BigDecimal total = cardBillsByMonth.get(card.getId()).getOrDefault(ym, BigDecimal.ZERO).add(cardInstExtra);
            if (total.compareTo(BigDecimal.ZERO) > 0) {
                byDay.computeIfAbsent(day, k -> new ArrayList<>())
                        .add(new CashFlowEvent(day, "Fatura: " + card.getName(), "EXPENSE",
                                total, "Fatura", "bg-primary", null));
            }
        }

        for (Entry e : simpleEntries) {
            if (e.getEntryDate() == null) continue;
            int day = e.getEntryDate().getDayOfMonth();
            String badge = "INCOME".equals(e.getType()) ? "bg-success bg-opacity-75" : "bg-warning text-dark";
            byDay.computeIfAbsent(day, k -> new ArrayList<>())
                    .add(new CashFlowEvent(day, e.getDescription(), e.getType(),
                            e.getAmount(), "Avulso", badge, null));
        }

        List<DayFlow> result = new ArrayList<>();

        BigDecimal netPast = BigDecimal.ZERO;
        for (int d = 1; d < today.getDayOfMonth(); d++) {
            for (CashFlowEvent ev : byDay.getOrDefault(d, List.of())) {
                netPast = "INCOME".equals(ev.type())
                        ? netPast.add(ev.amount()) : netPast.subtract(ev.amount());
            }
        }
        BigDecimal monthOpening = startBalance.subtract(netPast);

        BigDecimal running = monthOpening;
        for (int d = 1; d < today.getDayOfMonth(); d++) {
            List<CashFlowEvent> raw = byDay.getOrDefault(d, List.of());
            if (!raw.isEmpty()) {
                BigDecimal opening = running;
                List<CashFlowEvent> events = new ArrayList<>();
                for (CashFlowEvent ev : raw) {
                    running = "INCOME".equals(ev.type())
                            ? running.add(ev.amount()) : running.subtract(ev.amount());
                    events.add(new CashFlowEvent(ev.day(), ev.description(), ev.type(),
                            ev.amount(), ev.originLabel(), ev.badgeClass(), running));
                }
                result.add(new DayFlow(ym.atDay(d), false, true, opening, events, running));
            }
        }

        running = startBalance;
        for (int d = today.getDayOfMonth(); d <= ym.lengthOfMonth(); d++) {
            LocalDate date  = ym.atDay(d);
            boolean isToday = date.equals(today);
            List<CashFlowEvent> raw = byDay.getOrDefault(d, List.of());
            BigDecimal opening = running;
            List<CashFlowEvent> events = new ArrayList<>();
            for (CashFlowEvent ev : raw) {
                running = "INCOME".equals(ev.type())
                        ? running.add(ev.amount()) : running.subtract(ev.amount());
                events.add(new CashFlowEvent(ev.day(), ev.description(), ev.type(),
                        ev.amount(), ev.originLabel(), ev.badgeClass(), running));
            }
            if (!events.isEmpty() || isToday) {
                result.add(new DayFlow(date, isToday, false, opening, events, running));
            }
        }
        return result;
    }

    // ── Event/breakdown builders ──────────────────────────────────────────────

    private List<CashFlowEvent> buildEvents(BigDecimal opening,
                                             List<Entry> incomeItems, List<Entry> expenseItems,
                                             List<EntryInstallment> receivableInsts,
                                             List<EntryInstallment> payableInsts,
                                             List<Entry> simpleIncomeItems, List<Entry> simpleExpenseItems,
                                             List<CashFlowEvent> extraEvents) {
        List<CashFlowEvent> raw = new ArrayList<>();
        for (Entry e : incomeItems) {
            raw.add(new CashFlowEvent(dayOf(e), e.getDescription(), "INCOME", e.getAmount(), "Fixo", "bg-secondary", null));
        }
        for (Entry e : expenseItems) {
            raw.add(new CashFlowEvent(dayOf(e), e.getDescription(), "EXPENSE", e.getAmount(), "Fixo", "bg-secondary", null));
        }

        Map<String, BigDecimal> recByAcct    = new LinkedHashMap<>();
        Map<String, String>     recAcctNames = new LinkedHashMap<>();
        Map<String, Integer>    recAcctDays  = new LinkedHashMap<>();
        for (EntryInstallment inst : receivableInsts) {
            int day = inst.getDueDate() != null ? inst.getDueDate().getDayOfMonth() : 1;
            String key = (inst.getEntry().getAccount() != null ? inst.getEntry().getAccount().getId() : "0") + ":" + day;
            recByAcct.merge(key, inst.getAmount(), BigDecimal::add);
            recAcctNames.putIfAbsent(key, inst.getEntry().getAccount() != null ? inst.getEntry().getAccount().getName() : null);
            recAcctDays.putIfAbsent(key, day);
        }
        for (Map.Entry<String, BigDecimal> me : recByAcct.entrySet()) {
            int day = recAcctDays.get(me.getKey());
            String acctName = recAcctNames.get(me.getKey());
            raw.add(new CashFlowEvent(day, acctName != null ? "Recebíveis — " + acctName : "A Receber",
                    "INCOME", me.getValue(), "A Receber", "bg-success", null));
        }

        Map<String, BigDecimal> payByAcct    = new LinkedHashMap<>();
        Map<String, String>     payAcctNames = new LinkedHashMap<>();
        Map<String, Integer>    payAcctDays  = new LinkedHashMap<>();
        for (EntryInstallment inst : payableInsts) {
            int day = inst.getDueDate() != null ? inst.getDueDate().getDayOfMonth() : 1;
            String key = (inst.getEntry().getAccount() != null ? inst.getEntry().getAccount().getId() : "0") + ":" + day;
            payByAcct.merge(key, inst.getAmount(), BigDecimal::add);
            payAcctNames.putIfAbsent(key, inst.getEntry().getAccount() != null ? inst.getEntry().getAccount().getName() : null);
            payAcctDays.putIfAbsent(key, day);
        }
        for (Map.Entry<String, BigDecimal> me : payByAcct.entrySet()) {
            int day = payAcctDays.get(me.getKey());
            String acctName = payAcctNames.get(me.getKey());
            raw.add(new CashFlowEvent(day, acctName != null ? "Parcelas — " + acctName : "Parcelas",
                    "EXPENSE", me.getValue(), "Parcela", "bg-danger", null));
        }

        for (Entry e : simpleIncomeItems) {
            int day = e.getEntryDate() != null ? e.getEntryDate().getDayOfMonth() : 1;
            raw.add(new CashFlowEvent(day, e.getDescription(), "INCOME", e.getAmount(), "Avulso", "bg-success bg-opacity-50", null));
        }
        for (Entry e : simpleExpenseItems) {
            int day = e.getEntryDate() != null ? e.getEntryDate().getDayOfMonth() : 1;
            raw.add(new CashFlowEvent(day, e.getDescription(), "EXPENSE", e.getAmount(), "Avulso", "bg-warning text-dark", null));
        }
        raw.addAll(extraEvents);
        raw.sort(Comparator.comparingInt(CashFlowEvent::day));

        BigDecimal running = opening;
        List<CashFlowEvent> result = new ArrayList<>();
        for (CashFlowEvent ev : raw) {
            running = "INCOME".equals(ev.type()) ? running.add(ev.amount()) : running.subtract(ev.amount());
            result.add(new CashFlowEvent(ev.day(), ev.description(), ev.type(),
                    ev.amount(), ev.originLabel(), ev.badgeClass(), running));
        }
        return result;
    }

    private List<DailyBreakdown> buildDailyBreakdown(BigDecimal opening, List<CashFlowEvent> events) {
        Map<Integer, List<CashFlowEvent>> byDay = new LinkedHashMap<>();
        for (CashFlowEvent ev : events) {
            byDay.computeIfAbsent(ev.day(), k -> new ArrayList<>()).add(ev);
        }
        List<DailyBreakdown> result = new ArrayList<>();
        BigDecimal running = opening;
        for (Map.Entry<Integer, List<CashFlowEvent>> e : byDay.entrySet()) {
            BigDecimal dayOpen = running;
            running = e.getValue().get(e.getValue().size() - 1).runningBalance();
            result.add(new DailyBreakdown(e.getKey(), dayOpen, e.getValue(), running));
        }
        return result;
    }

    // ── Utilities ─────────────────────────────────────────────────────────────

    private int dayOf(Entry e) {
        return e.getDayOfMonth() != null ? e.getDayOfMonth() : 1;
    }

    private BigDecimal sumEntries(List<Entry> items) {
        return items.stream().map(Entry::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private YearMonth billingMonthFor(CreditCard card, LocalDate chargeDate) {
        int closing = card.getClosingDay();
        int due     = card.getDueDay();
        YearMonth closingMonth = chargeDate.getDayOfMonth() <= closing
                ? YearMonth.from(chargeDate)
                : YearMonth.from(chargeDate).plusMonths(1);
        return due > closing ? closingMonth : closingMonth.plusMonths(1);
    }

    /**
     * Distribui o valor em aberto do cartão pelo mês de vencimento das faturas.
     * O cartão não registra qual fatura cada pagamento quitou, então considera que os pagamentos
     * quitam as mais antigas: as faturas a vencer são preenchidas da mais nova para a mais antiga,
     * e o restante (faturas vencidas ou valor sem lançamento) fica no vencimento do mês atual.
     */
    private Map<YearMonth, BigDecimal> allocateCardBills(CreditCard card, List<Entry> entries, LocalDate today) {
        TreeMap<YearMonth, BigDecimal> invoices = new TreeMap<>();
        for (Entry e : entries) {
            YearMonth closingMonth;
            if (e.getInvoiceMonth() != null && !e.getInvoiceMonth().isBlank()) {
                closingMonth = YearMonth.parse(e.getInvoiceMonth());
            } else if (e.getEntryDate() != null) {
                closingMonth = card.closingMonthFor(e.getEntryDate());
            } else {
                continue;
            }
            YearMonth dueMonth = dueMonthOf(card, closingMonth);
            if (isDuePast(card, dueMonth, today)) continue;
            invoices.merge(dueMonth, "INCOME".equals(e.getType()) ? e.getAmount().negate() : e.getAmount(),
                    BigDecimal::add);
        }

        Map<YearMonth, BigDecimal> bills = new HashMap<>();
        BigDecimal remaining = card.getUsedAmount();
        for (Map.Entry<YearMonth, BigDecimal> invoice : invoices.descendingMap().entrySet()) {
            BigDecimal bill = invoice.getValue().min(remaining);
            if (bill.compareTo(BigDecimal.ZERO) <= 0) continue;
            bills.put(invoice.getKey(), bill);
            remaining = remaining.subtract(bill);
        }
        if (remaining.compareTo(BigDecimal.ZERO) > 0) {
            bills.merge(YearMonth.from(today), remaining, BigDecimal::add);
        }
        return bills;
    }

    private boolean isCardRecurring(Entry e, Map<Long, Map<YearMonth, BigDecimal>> activeCardBills) {
        return "EXPENSE".equals(e.getType()) && e.getCreditCard() != null
                && activeCardBills.containsKey(e.getCreditCard().getId());
    }

    /**
     * Soma as cobranças recorrentes ainda não lançadas à fatura em que cada uma cai.
     * Devolve o total de recorrentes por mês de vencimento. Depois de lançada, a cobrança
     * vira movimentação do cartão e passa a ser contada por allocateCardBills.
     */
    private Map<YearMonth, BigDecimal> addRecurringToCardBills(
            List<Entry> cardRecurring, Map<Long, Map<YearMonth, BigDecimal>> cardBillsByMonth,
            YearMonth currentMonth, int monthsAfter, LocalDate today) {
        Map<YearMonth, BigDecimal> totals = new HashMap<>();
        for (Entry rec : cardRecurring) {
            CreditCard card = rec.getCreditCard();
            for (int i = 0; i <= monthsAfter; i++) {
                YearMonth chargeMonth = currentMonth.plusMonths(i);
                if (!entryService.appliesThisMonth(rec, chargeMonth)) continue;
                if (chargeMonth.toString().equals(rec.getLastAppliedMonth())) continue;

                LocalDate chargeDate = chargeMonth.atDay(Math.min(dayOf(rec), chargeMonth.lengthOfMonth()));
                YearMonth dueMonth = dueMonthOf(card, card.closingMonthFor(chargeDate));
                // Cobrança atrasada cuja fatura já venceu entra no próximo vencimento
                if (isDuePast(card, dueMonth, today)) dueMonth = currentMonth.plusMonths(1);

                cardBillsByMonth.get(card.getId()).merge(dueMonth, rec.getAmount(), BigDecimal::add);
                totals.merge(dueMonth, rec.getAmount(), BigDecimal::add);
            }
        }
        return totals;
    }

    private YearMonth dueMonthOf(CreditCard card, YearMonth closingMonth) {
        return card.getDueDay() > card.getClosingDay() ? closingMonth : closingMonth.plusMonths(1);
    }

    private boolean isDuePast(CreditCard card, YearMonth dueMonth, LocalDate today) {
        return dueMonth.atDay(Math.min(card.getDueDay(), dueMonth.lengthOfMonth())).isBefore(today);
    }

    private LocalDate cardNextDueDate(CreditCard card) {
        YearMonth current = YearMonth.now();
        int due = card.getDueDay();
        return current.atDay(Math.min(due, current.lengthOfMonth()));
    }
}
