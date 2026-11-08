# Modelagem de dados

Modelos conceitual, lógico e físico do Financial Manager Lite, montados a partir das
migrations Flyway (`src/main/resources/db/migration`) e das entidades JPA (`model/`).

---

## 1. Modelo conceitual

Todo dado pertence a um **usuário**. O usuário cadastra **bancos**, e a eles ligam-se
**contas** e **cartões de crédito**. Toda movimentação financeira é um **lançamento**,
que pode sair de uma conta ou de um cartão. Lançamentos parcelados geram **parcelas**.
O usuário define **orçamentos** por categoria e mês, e monta **projeções de gastos**
para simular compras futuras.

```mermaid
erDiagram
    USUARIO ||--o{ BANCO : "cadastra"
    USUARIO ||--o{ CONTA : "possui"
    USUARIO ||--o{ CARTAO_CREDITO : "possui"
    USUARIO ||--o{ LANCAMENTO : "registra"
    USUARIO ||--o{ CATEGORIA : "define"
    USUARIO ||--o{ ORCAMENTO : "planeja"
    USUARIO ||--o{ PROJECAO_GASTOS : "simula"

    BANCO |o--o{ CONTA : "agrupa"
    BANCO |o--o{ CARTAO_CREDITO : "emite"
    CARTAO_CREDITO ||--o{ NUMERO_CARTAO : "tem (físico, virtual...)"

    CONTA |o--o{ LANCAMENTO : "movimenta"
    CARTAO_CREDITO |o--o{ LANCAMENTO : "recebe compras"
    LANCAMENTO ||--o{ PARCELA : "divide-se em"

    PROJECAO_GASTOS ||--o{ ITEM_PROJECAO : "contém"
    LANCAMENTO |o--o{ ITEM_PROJECAO : "referenciado por"
    CARTAO_CREDITO |o--o{ ITEM_PROJECAO : "referenciado por"
```

### Lançamento: um conceito, três formas

O lançamento (`Entry`) é o centro do modelo. O campo `mode` define a forma:

| `mode`        | O que representa                                   | Campos usados                                                  |
|---------------|----------------------------------------------------|----------------------------------------------------------------|
| `SIMPLE`      | Receita ou despesa única                           | `entry_date`, `invoice_month` (quando é no cartão), `applied`  |
| `RECURRING`   | Modelo que se repete (salário, aluguel)            | `frequency` (`MONTHLY`/`ANNUAL`), `day_of_month`, `last_applied_month`, `auto_apply` |
| `INSTALLMENT` | Parcelamento ou dívida, com parcelas em `entry_installments` | `total_installments`, `paid_installments`, `paid_amount`, `installment_amount` |

O campo `direction` diz quem deve a quem: `STANDARD` (gasto comum), `PAYABLE`
(o usuário deve a alguém) ou `RECEIVABLE` (alguém deve ao usuário, com o nome em `person_name`).
Parcelamentos de receita (`type = INCOME`) são sempre `RECEIVABLE`.

### Ciclo da movimentação agendada

Movimentações `SIMPLE` com data futura em conta (ou sem destino), incluindo transferências,
nascem agendadas: aparecem na lista, mas só alteram o saldo quando a data chega. Compras no
cartão entram direto na fatura e já nascem lançadas.

```mermaid
stateDiagram-v2
    [*] --> AGENDADA : data futura (applied = false)
    [*] --> LANCADA : data de hoje/passada ou compra no cartão (applied = true)
    AGENDADA --> LANCADA : a data chega, e o saldo da conta é atualizado
    LANCADA --> [*]
```

A virada é feita por `RecurringSchedulerService.applyDueScheduled()`, que roda à meia-noite
(`@Scheduled(cron = "0 0 0 * * *")`) e também quando a aplicação sobe
(`ApplicationReadyEvent`). Assim, nada fica para trás se o servidor estava desligado.

### Ciclo de status do parcelamento

Vale para lançamentos `INSTALLMENT` (regras em `EntryService`):

```mermaid
stateDiagram-v2
    [*] --> ACTIVE : parcelamento criado
    [*] --> SETTLED : criado com todas as parcelas já pagas
    ACTIVE --> ACTIVE : parcela paga (ainda restam parcelas)
    ACTIVE --> SETTLED : última parcela paga
    ACTIVE --> IN_DEFAULT : marcado como inadimplente (juros, multa, data)
    IN_DEFAULT --> SETTLED : parcelas restantes pagas
    SETTLED --> [*]
```

- **Pagar parcela** (`payNextInstallment` / `confirmInstallment`): soma em `paid_amount` e
  `paid_installments` e confirma a parcela. Quando `paid_installments >= total_installments`,
  o status vira `SETTLED`.
- **Marcar inadimplência** (`markDefault`): status `IN_DEFAULT`, guardando `interest_rate`,
  `late_fee_rate` e `default_since_date`, que alimentam a projeção de juros.
- O comentário da entidade cita `CANCELLED`, mas nenhum código grava esse valor hoje.

---

## 2. Modelo lógico

Tabelas, chaves e colunas principais. Todas as tabelas têm também `created_at`.

```mermaid
erDiagram
    users {
        bigint id PK
        varchar name
        varchar email UK
        varchar password "hash BCrypt"
    }
    banks {
        bigint id PK
        bigint user_id FK
        varchar name
        boolean active
    }
    accounts {
        bigint id PK
        bigint user_id FK
        bigint bank_id FK "opcional"
        varchar name
        varchar type
        numeric balance
        boolean active
    }
    credit_cards {
        bigint id PK
        bigint user_id FK
        bigint bank_id FK "opcional"
        varchar name
        numeric credit_limit
        numeric used_amount
        int closing_day
        int due_day
        decimal rotating_credit_rate
        decimal installment_rate
        decimal iof_daily_rate
        boolean active
    }
    card_numbers {
        bigint id PK
        bigint credit_card_id FK
        varchar last_four_digits
        varchar type "DEBITO, CREDITO, VIRTUAL, FISICO"
    }
    entries {
        bigint id PK
        bigint user_id FK
        bigint account_id FK "opcional"
        bigint credit_card_id FK "opcional"
        bigint bank_id FK "opcional"
        varchar description
        numeric amount
        varchar type "EXPENSE, INCOME"
        varchar mode "SIMPLE, RECURRING, INSTALLMENT"
        varchar direction "STANDARD, PAYABLE, RECEIVABLE"
        varchar status "ACTIVE, SETTLED, IN_DEFAULT"
        boolean applied "false = agendada"
        date entry_date
        varchar invoice_month "yyyy-MM"
        int total_installments
        int paid_installments
    }
    entry_installments {
        bigint id PK
        bigint entry_id FK
        int installment_number
        numeric amount
        date due_date
        boolean confirmed
    }
    budgets {
        bigint id PK
        bigint user_id FK
        varchar category
        varchar period "yyyy-MM"
        numeric limit_amount
        numeric spent_amount
    }
    user_categories {
        bigint id PK
        bigint user_id FK
        varchar name
    }
    spending_projections {
        bigint id PK
        bigint user_id FK
        varchar name
        varchar mode "INCLUDE, EXCLUDE_FROM_ALL"
    }
    spending_projection_items {
        bigint id PK
        bigint projection_id FK
        bigint entry_id FK "opcional"
        bigint card_id FK "opcional"
        varchar item_type "ENTRY, CARD, CUSTOM"
        numeric custom_amount
        boolean excluded
        boolean confirmed
    }

    users ||--o{ banks : ""
    users ||--o{ accounts : ""
    users ||--o{ credit_cards : ""
    users ||--o{ entries : ""
    users ||--o{ budgets : ""
    users ||--o{ user_categories : ""
    users ||--o{ spending_projections : ""
    banks |o--o{ accounts : ""
    banks |o--o{ credit_cards : ""
    banks |o--o{ entries : ""
    credit_cards ||--o{ card_numbers : ""
    accounts |o--o{ entries : ""
    credit_cards |o--o{ entries : ""
    entries ||--o{ entry_installments : ""
    spending_projections ||--o{ spending_projection_items : ""
    entries |o--o{ spending_projection_items : ""
    credit_cards |o--o{ spending_projection_items : ""
```

**Restrições de unicidade** (conferidas no SQL):

| Tabela               | UNIQUE                            |
|----------------------|-----------------------------------|
| `users`              | `email`                           |
| `entry_installments` | `(entry_id, installment_number)`  |
| `budgets`            | `(user_id, category, period)`     |
| `user_categories`    | `(user_id, name)`                 |

---

## 3. Modelo físico (PostgreSQL)

### Migration de cada tabela

| Migration                     | Cria                                              | Índices                                                    |
|-------------------------------|---------------------------------------------------|------------------------------------------------------------|
| `V1__users.sql`               | `users`                                           | (UNIQUE em `email`)                                         |
| `V2__banks_accounts.sql`      | `banks`, `accounts`                               | —                                                          |
| `V3__credit_cards.sql`        | `credit_cards`, `card_numbers`                    | —                                                          |
| `V4__entries.sql`             | `entries`, `entry_installments`                   | `idx_entries_user_date`, `idx_entries_user_mode`, `idx_entries_credit_card`, `idx_entry_installments` |
| `V5__budgets_categories.sql`  | `budgets`, `user_categories`                      | `idx_budgets_user_period`, `idx_user_categories_user`      |
| `V6__spending_projections.sql`| `spending_projections`, `spending_projection_items` | —                                                        |
| `V7__entries_applied.sql`     | coluna `entries.applied` (`DEFAULT TRUE`)         | —                                                          |
| `V8__fix_income_installment_direction.sql` | correção de dados: parcelamentos de receita passam a `RECEIVABLE` | —                         |
| `V9__schedule_future_entries_without_destination.sql` | correção de dados: futuras sem conta nem cartão viram agendadas | —           |

Migrations já aplicadas nunca são editadas, porque o Flyway valida o checksum de cada uma.
Mudanças de schema e correções de dados entram sempre como uma migration nova (V7 a V9).

### Escolhas feitas

- **Chaves primárias:** `BIGINT GENERATED ALWAYS AS IDENTITY`, a identidade padrão SQL do
  PostgreSQL, sem `SERIAL` nem sequence manual.
- **Dinheiro:** `NUMERIC(15,2)` em todos os valores, mapeado para `BigDecimal` no Java.
  Nunca `float`/`double`.
- **Taxas:** `DECIMAL` com mais casas que os valores. Por exemplo, `iof_daily_rate DECIMAL(8,6)`
  com padrão `0.000082`, e juros como `DECIMAL(7,4)`. Os padrões de juros, multa e IOF do cartão
  ficam no próprio banco (`DEFAULT`).
- **Exclusão em cascata a partir do usuário:** toda FK `user_id` é `ON DELETE CASCADE`, assim
  como `card_numbers → credit_cards`, `entry_installments → entries` e os itens da projeção.
- **Vínculos opcionais preservam o histórico:** `bank_id`, `account_id` e `credit_card_id` em
  `accounts`, `credit_cards` e `entries` são `ON DELETE SET NULL`. Apagar um banco ou cartão não
  apaga os lançamentos. Na aplicação, contas, bancos e cartões são desativados (`active = false`).
- **`applied` com `DEFAULT TRUE`:** ao adicionar a coluna na V7, tudo o que já existia ficou
  como lançado, que era o comportamento anterior. Só as movimentações novas com data futura
  nascem `false`.
- **Fuso horário fixo:** a aplicação roda em `America/Sao_Paulo`
  (`TimeZone.setDefault` em `FinancialManagerLiteApplication`). Assim, "hoje" para agendamentos
  e recorrências é o dia no Brasil, mesmo com o servidor em outro fuso.
- **Mês como texto:** `period`, `invoice_month` e `last_applied_month` são `VARCHAR(7)` no
  formato `yyyy-MM` (`YearMonth.toString()`), o que facilita comparar e agrupar por mês.
- **Lançamentos em tabela única:** os três `mode` dividem a tabela `entries`, com colunas
  anuláveis para cada forma. É um discriminador manual em `String`, sem herança JPA.
- **Enumerações como `VARCHAR`:** `type`, `mode`, `direction`, `status` e outras são texto.
  **Não há `CHECK` no banco**: os valores válidos são garantidos pela aplicação. Só
  `card_numbers.type` usa `@Enumerated(EnumType.STRING)`.
- **Categorias por nome:** `entries.category` e `budgets.category` guardam o nome da categoria,
  sem FK para `user_categories`.
- **Índices:** voltados às consultas mais comuns, como extrato por usuário e data
  (`user_id, entry_date DESC`), filtro por tipo de lançamento (`user_id, mode`), fatura do
  cartão (`credit_card_id`) e orçamento do mês (`user_id, period`).
- **Schema controlado pelo Flyway:** o Hibernate roda com `ddl-auto: validate`, então só confere
  se as entidades batem com o banco e nunca altera o schema. Em desenvolvimento, o H2 roda em
  `MODE=PostgreSQL` com as mesmas migrations.
