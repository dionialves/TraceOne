# Indicadores a partir de resumos persistidos por minuto

> Atualização: a ingestão voltou a persistir `ping_sample`, com ACK após a gravação bruta e agregação independente a cada 60 segundos. O coletor mantém a fila SQLite e a limpeza é incremental, sem bloqueio do progresso. Veja [Fila persistente e agregação agendada](fila-persistente.md).

## Fluxo

O app grava os pings recebidos do coletor em `ping_sample`. A aplicação não mantém histórico bruto em memória. Um processo agendado agrega novos IDs no PostgreSQL a cada 60 segundos e grava `ping_aggregate` com resolução de 60000 ms. A [publicação progressiva](dashboard-disponibilidade.md) usa os minutos consolidados e o histórico de outras resoluções para manter as janelas relativas. Os períodos personalizados reutilizam blocos completos da projeção `ping_trend` e consultam o histórico somente para os trechos restantes.

Cada resumo é identificado por `(host_id, target, resolution, bucket_at)`. O minuto é UTC, definido pelo horário da medição, em intervalo semiaberto `[início, início + 60000)`. Contém `total_pings`, `healthy`, `degraded`, `lost`, `errors`, `latency_sum` e `last_sample_at`. Respostas acima do `latency_limit` da própria amostra são degradadas. Timeout e erro ICMP contam como perda; erros internos ficam separados. Total bruto = saudáveis + degradados + perdas + erros. O denominador dos percentuais exclui erros internos.

Média = soma das latências / quantidade de respostas. Nunca se faz média simples das médias de minutos ou de hosts. Disponibilidade técnica = 100 × respostas / tentativas válidas; operacional = 100 × saudáveis / tentativas válidas. Grupos somam as contagens e somas antes de calcular as médias e percentuais.

## Retomada e consistência

`ping_aggregation_progress` mantém `raw_cursor_id` (último ID bruto consumido), `cursor_id` (revisão monotônica dos resumos), o limite de trabalho da execução, o horário de processamento e o limite de minutos completos consolidados. Os IDs brutos podem ser menores que a revisão após a transição da agregação direta; a seleção usa exclusivamente o cursor bruto. Não contém pings nem objetos serializados.

1. Capturar o limite de IDs confirmados sob `ping_ingestion_guard`, usando uma transação curta. Todos os escritores devem respeitar esse bloqueio antes de alocar IDs; gravações externas e reutilização/alteração de IDs não são suportadas.
2. Selecionar até o limite configurado de novos IDs até esse limite. A seleção não filtra por horário: seis horas pendentes continuam elegíveis.
3. Ler a página de pings e agrupar suas contribuições por minuto.
4. Somar as contribuições nos resumos existentes ou criar os ausentes na resolução de um minuto.
5. Atualizar o cursor na mesma transação. `FOR UPDATE` na linha de progresso serializa somente agregadores. A ingestão bruta e a limpeza não precisam desse bloqueio. Rollback desfaz resumos, consolidações e cursor juntos; repetir um lote não duplica valores.
6. Respeitar as pausas e os limites de cada ciclo. A tabela `ping_raw_target` conserva o ID final e o instante de referência até concluir o corte. Ao retomar, publicar o corte original antes de capturar novos IDs.

Um minuto pode receber contribuições de muitos lotes. Pings atrasados corrigem o resumo do seu minuto original. O resumo do minuto atual também pode estar persistido, mas as consultas excluem minutos ainda abertos. Não há fila de pings futuros em memória.

As consultas usam uma transação `REPEATABLE_READ`, incluindo progresso, totais e série, para não misturar versões de lotes. O agrupamento de totais é por host/IP. A série usa os intervalos definidos por `AvailabilityPeriod`, com somas no banco e percentuais calculados no servidor. O navegador recebe apenas os pontos finais, sem carregar todos os minutos.

## Atualização e precisão

Períodos suportados: 5, 15 e 30 min; 1, 3, 6 e 12 h; 1, 2, 7 e 30 dias; 3 e 6 meses; 1 e 2 anos. A API mantém compatibilidade com consultas antigas de 8 horas. O período termina no limite consolidado de minutos completos, ancorado na captura do limite de IDs da execução concluída. Durante recuperação, o limite completo anterior é preservado e `load.phase=CATCHING_UP`. Antes da primeira execução concluída, os resultados são explicitamente parciais. A interface mostra o horário consolidado e o processamento pendente/desatualizado.

As bordas são alinhadas ao minuto, não a uma janela móvel exata ao segundo. A atualização pode levar aproximadamente dois minutos com o intervalo padrão. Resultados atrasados podem corrigir minutos antigos.

O status de coleta considera a última medição nos resumos recentes, com tolerância de intervalo de agregação + dois minutos. A cor continua combinando perda nas janelas de 5 min, 1 h e 8 h e limites de latência de 15/20 ms. Os antigos diagnósticos de sequências individuais e cobertura entre pings não são reconstruídos: não são necessários aos campos atuais do painel.

## Retenção e migração

O esquema cria `ping_aggregate` e `ping_aggregation_progress` automaticamente. Na primeira execução o cursor começa em zero e agrega todos os pings ainda disponíveis no banco, em lotes. Não precisa de backfill manual. Dados brutos já excluídos não podem ser recuperados de checkpoints antigos por esta implementação.

A limpeza respeita a retenção configurada em minutos quando a retenção está ativa, mas só apaga pings cujo ID já foi processado. Isso protege atrasos de seis horas ou mais. Uma parada prolongada da agregação pode aumentar o uso de disco; monitore os eventos de falha e o cursor. Os resumos por minuto e as consolidações vencem conforme a idade original: cada nível anterior à resolução final alimenta somente o próximo, marca a origem atomicamente para exclusão e a limpeza remove os registros marcados em lotes. A resolução de 5 minutos é o destino final permanente e não expira; histórico legado mais grosso continua disponível sem novas promoções. O limite de retenção das amostras brutas não limita as consultas históricas. Os IDs permanecem monotônicos mesmo quando todos os pings já processados foram limpos.

Na inicialização, `schema.sql` exclui automaticamente as cinco tabelas aposentadas: `analytics_checkpoint_part`, `analytics_checkpoint`, `analytics_checkpoint_block`, `analytics_checkpoint_guard` e `host_latency_policy`. A exclusão usa `IF EXISTS`, na ordem das dependências e sem `CASCADE`; pode ser repetida sem afetar as seis tabelas ativas. Os checkpoints antigos e limites por host são excluídos definitivamente. O limite atual permanece em cada amostra (`ping_sample.latency_limit`).

Na implantação, execute apenas uma versão da aplicação por banco. Não mantenha simultaneamente uma versão antiga cuja limpeza não protege os pings pendentes.

## Configuração

### Agregação de dados

Em **Configuração → Serviços → Agregação de dados**, configure cada destino. Instalações existentes preservam os valores já salvos de ativação, frequência, lote e atraso inicial. Os campos novos recebem os padrões abaixo.

| Destino | Prioridade | Intervalo | Atraso inicial | Por lote | Por ciclo | Lotes | Tempo | Pausa | Consulta / transação / bloqueio |
|---|---|---|---|---|---|---|---|---|---|
| 1 min | Máxima | 1 min | 0 | 5.000 pings | 100.000 | 20 | 45 s | 50 ms | 10 s / 15 s / 1 s |
| 2 min | Média | 5 min | 2 min | 1.000 resumos | 10.000 | 10 | 20 s | 200 ms | 3 s / 5 s / 500 ms |
| 5 min | Baixa | 10 min | 5 min | 1.000 resumos | 15.000 | 15 | 30 s | 300 ms | 3 s / 5 s / 500 ms |

O serviço executa um ciclo por vez e verifica prioridades entre lotes. O intervalo conta desde o início. Ao atingir o primeiro limite, o serviço termina o lote em andamento e deixa o saldo para outra execução. A duração na tabela inclui processamento, espera, pausas e retentativas. Para evitar atraso crescente, compare o volume confirmado por minuto com a entrada de novos pings.

Os ciclos históricos cedem a vez quando há trabalho bruto pendente, atraso acima de 2 minutos, fila por conexão ou uso de pelo menos 70% do pool. As janelas de leitura são de 2 e 5 minutos. A reserva ocorre antes da leitura e libera o bloqueio de ingestão. Em caso de timeout, o lote diminui e o serviço espera 10, 20 e 40 segundos entre tentativas, respeitando o tempo do ciclo. A recuperação do lote é gradual.

Em uma base com legado, confira com `EXPLAIN` o plano de leitura por resolução, intervalo e ordem de cursor. Se houver ordenação cara, avalie índices em `ping_aggregate(resolution,bucket_at,host_id,target)` e, enquanto existir, `ping_minute(minute_at,host_id,target)` em janela de manutenção. A atualização não cria esses índices nas tabelas grandes.

A retenção continua em Disponibilidade. Desativar impede novos ciclos e interrompe o ciclo atual entre transações, sem cancelar a ingestão ou a limpeza já autorizada pelo cursor. O histórico operacional conserva os últimos 1.000 ciclos em `ping_aggregation_execution` e as respectivas etapas em `ping_aggregation_execution_stage`. Clique na data de início do ciclo no histórico de execuções para abrir o modal de resumo e etapas do ciclo. Cada etapa registra início, término, status e contagens de origem e destino confirmadas após as transações. O limite vale também para todos os níveis históricos que alimentam uma resolução seguinte. O cursor parcial em `ping_history_promotion` permite retomar sem duplicar contribuições; o destino parcial permanece invisível até a publicação do corte completo. Os registros de destino contabilizam criações e atualizações por lote, não chaves únicas no ciclo; lotes históricos sem registros de origem não entram na contagem de processamento. A última etapa agrega de 2 para 5 minutos; os resumos de 5 minutos são armazenados por tempo indeterminado. Ciclos anteriores à implantação não têm detalhes de etapa. Não armazena os logs técnicos nem os indicadores de disponibilidade.

## Operação

```sh
docker compose logs --tail=100 app
docker compose exec -T app tail -n 30 /var/log/routiva/indicators.log
```

Eventos: `MINUTE_BATCH_COMMITTED` (cursor, limite, quantidade de pings e resumos), `MINUTE_AGGREGATION_COMPLETED` (duração do ciclo) `MINUTE_AGGREGATION_STOPPED` (serviço desativado durante o ciclo) e `MINUTE_AGGREGATION_FAILED` (retentativa no próximo ciclo). O cursor é durável por lote, mesmo se um ciclo longo for interrompido.

Para consultar a posição, no PostgreSQL:

```sql
SELECT * FROM ping_aggregation_progress;
SELECT resolution, count(*) AS summaries, min(bucket_at), max(bucket_at) FROM ping_aggregate GROUP BY resolution ORDER BY resolution;
```

Consultas não utilizam `ping_sample` nem checkpoints. Cache permanece desabilitado para medir primeiro o custo real das consultas agregadas.

## Validação

```sh
mvn test -Dcollector.enabled=false
node --test src/test/js/*.test.cjs
```

As suítes `MinuteAggregationTests`, `MinuteReportTests`, `HistoricalAvailabilityTests` e `AvailabilityDashboardTests` usam H2 por padrão. Para repetir no PostgreSQL, use um banco **exclusivo de testes**, usuário `postgres` e senha `routiva-test-only`:

```sh
ROUTIVA_TEST_JDBC_URL=jdbc:postgresql://127.0.0.1:PORTA/postgres mvn -Dtest=MinuteAggregationTests,MinuteReportTests,HistoricalAvailabilityTests,AvailabilityDashboardTests test
```

Cada teste cria e remove seu próprio esquema. Cobertura: lotes no mesmo minuto, seis horas pendentes, reinício, rollback, concorrência, IDs com lacunas, atraso, troca de IP, retenção protegida, limites históricos, média ponderada, períodos alinhados, paginação e consultas sem dados brutos.

## Períodos e agrupamentos do gráfico

| Período | Agrupamento |
|---|---|
| 5, 15 e 30 minutos | 1 minuto |
| 1 hora | 2 minutos |
| 3 horas | 5 minutos |
| 6 horas | 10 minutos |
| 12 horas | 15 minutos |
| 1 dia | 30 minutos |
| 2 dias | 1 hora |
| 7 dias | 4 horas |
| 30 dias | 1 dia |
| 3 e 6 meses | 1 semana |
| 1 e 2 anos | 1 mês |

Meses/anos são subtraídos no calendário de `America/Sao_Paulo`, com semanas iniciadas na segunda-feira. Dias e meses do gráfico começam à meia-noite nesse fuso. Os extremos são recortados ao período pedido e marcados como parciais; uma janela anual pode conter 13 pontos. Intervalos sem tentativas válidas permanecem sem dados. A chave `minutes` das URLs permanece compatível; para períodos de meses/anos, seu valor identifica uma opção, não uma duração fixa em minutos.

As três resoluções ativas e respectivas retenções estão descritas em [Dashboard de disponibilidade](dashboard-disponibilidade.md). A inicialização cria a visão de leitura `ping_aggregate_history` sem copiar o histórico legado nem alterar cursores ou marcas de retenção. O agendador consolida os minutos vencidos diretamente para a resolução seguinte em `ping_aggregate`. A limpeza remove somente os resumos marcados e elimina a tabela legada quando vazia; a consulta usa blocos completos sem sobreposição.

`observedMillis` representa a média de minutos com tentativas válidas por host selecionado. As durações dos detalhes dos cartões são estimativas calculadas sobre essa cobertura, e não sobre toda a duração de um ponto semanal/mensal. Os percentuais continuam ponderados pela quantidade de pings. A indicação de início do histórico é baseada no primeiro resumo disponível dos hosts selecionados, não em um corte artificial de 48 horas.
