# Dashboard de disponibilidade

## Fluxo atual

O coletor grava os resultados em `ping_sample`. O agendador de agregação processa os IDs confirmados em lotes transacionais, atualizando somente os registros de resolução 60000 (1 minuto) em `ping_aggregate` e o cursor durável. Pings atrasados aceitos dentro da janela de reprocessamento atualizam o minuto de medição original, inclusive após reinício. O mesmo agendador executa a compactação sequencial do histórico vencido. A ativação, a frequência e o tamanho do lote são configuráveis em **Configuração → Serviços**. A retenção e o intervalo de limpeza permanecem em **Configuração → Disponibilidade**. Não existe mais agendador de publicação, snapshot ou cache de indicadores.

O backend consulta somente os hosts e o período solicitados nas APIs de disponibilidade, painéis de equipamentos, mapa e indicadores de grupos. Cada consulta usa histórico consolidado e contadores aditivos (respostas saudáveis, degradadas, perdas, erros, soma da latência e minutos válidos). Percentuais e médias são calculados com os contadores, não pela média de percentuais. Os objetos gerados existem apenas durante a requisição. O limite temporal dos períodos relativos é `ping_aggregation_progress.complete_through`; o minuto em curso não é considerado.

## Resoluções e retenções

| Resolução | Retenção padrão (dias) |
| --- | ---: |
| 1 minuto | 15 |
| 2 minutos | 30 |
| 5 minutos | Indefinida |

O armazenamento ativo em `ping_aggregate` usa 1, 2 e 5 minutos. A chave é (host_id, target, resolution, bucket_at). Os resumos contêm contadores, cobertura e extremos de latência quando conhecidos. Em uma base nova, nos primeiros 15 dias só existe histórico por minuto. A idade é medida desde a coleta original: ao ultrapassar a retenção de 1 minuto, os dados passam para 2 minutos (padrão 15 dias); ao ultrapassar a retenção de 2 minutos, passam para 5 minutos (padrão 30 dias). A resolução de 5 minutos é final e permanente. As resoluções legadas de 10 minutos até 2 dias já materializadas permanecem legíveis e não são reagrupadas nem excluídas por idade; seus cortes publicados são preservados para evitar dupla contagem. A migração cancela as promoções parciais obsoletas sem apagar os dados; as cópias incompletas de destino permanecem fora da faixa legível. Não se reconstrói granularidade de 5 minutos de dados previamente compactados.

Cada transferência grava exclusivamente o próximo nível, em transações de até o limite configurado de registros de origem. Um intervalo parcialmente processado persiste seu limite e cursor em `ping_history_promotion`, atomicamente com as contribuições ao destino. A origem continua visível e não pode ser excluída até a última transação, que avança a marca durável em `ping_history_retention` e remove o cursor parcial. A ingestão não reabre minutos já congelados para compactação; outros minutos elegíveis continuam recebendo pings atrasados. A retomada respeita o intervalo já iniciado mesmo se a retenção for alterada. Os registros anteriores à marca deixam de participar das consultas imediatamente, mesmo antes da exclusão física. O cursor bruto marca as amostras já processadas. A limpeza, quando habilitada, exclui dados marcados em transações limitadas pelo tamanho de lote configurado, respeitando também a retenção bruta opcional. Os cortes preservam blocos completos, podendo ultrapassar ligeiramente a idade configurada. Para a transição não divisível (2 → 5 minutos), os resumos são subdivididos nas fronteiras necessárias antes da compactação, preservando contadores exatos. Aumentar a retenção não restaura granularidade já removida. A retenção fina deve cobrir a janela de reprocessamento.

A consulta seleciona blocos completos de diferentes resoluções, sem contagem duplicada. Quando o histórico fino já expirou, as bordas dos intervalos são ajustadas aos blocos ainda disponíveis; um período que não contém um bloco completo deve ser ampliado. Os dados não são interpolados. As fronteiras de alteração da política de classificação também dividem os blocos para preservar as regras históricas.

O relatório de indisponibilidade por minuto exige histórico de um minuto (por exemplo, para contar minutos atingidos e minutos com perda total). Períodos fora dessa retenção têm cobertura parcial ou indisponível; agregações maiores não permitem reconstruir os minutos individuais.

## Agrupamento automático da apresentação

| Período | Agrupamento |
| --- | --- |
| 5, 15 e 30 minutos; 1 e 3 horas | 1 minuto |
| 6 horas | 5 minutos |
| 8 horas (compatibilidade) | 15 minutos |
| 12 horas e 1 dia | 10 minutos |
| 2 dias | 30 minutos |
| 7 dias | 1 hora |
| 30 dias | 12 horas |
| 3 meses | 1 dia |
| 6 meses, 1 ano e 2 anos | 2 dias |

## Migração

A inicialização copia as tabelas legadas `ping_minute` e `ping_rollup` para `ping_aggregate`, preservando os contadores, extremos existentes, cursor bruto e marcas de retenção. A cópia é realizada em transações de até 50.000 registros, percorrendo a chave primária de origem. O destino e o checkpoint em `ping_aggregate_migration` são confirmados na mesma transação; conflitos da chave já existente são ignorados, sem sobrescrever o destino. Somente depois de percorrer integralmente ambas as fontes as tabelas antigas são removidas. Uma interrupção retoma no último lote confirmado, sem somar novamente os registros já copiados. O evento `LEGACY_AGGREGATE_MIGRATION` no log de inicialização informa origem, registros processados e inseridos por lote, acumulados por origem e duração, após cada commit. Pare a versão anterior antes de migrar; não execute as versões simultaneamente. O processo pode exigir espaço adicional aproximadamente equivalente às tabelas e índices antigos, além de WAL, e interromper a disponibilidade enquanto a inicialização copia a base. Faça backup antes da atualização.

A primeira agregação após a mudança elimina rollups redundantes das versões anteriores quando a base por minuto é autoritativa e define `rollup_format=3` e `rollups_ready=TRUE`. Os minutos existentes são compactados progressivamente, sem reconstruir todas as resoluções. Se uma versão anterior já expirou minutos e há consolidações abaixo da marca, a migração é bloqueada para não descartar a única cópia histórica; é necessário um procedimento específico de recuperação. Não há reconstrução de indicadores em memória. Faça backup, verifique espaço em disco e acompanhe os logs antes de migrar em produção.

Monitore `MINUTE_BATCH_COMMITTED`, `MINUTE_AGGREGATION_COMPLETED` e `HISTORY_CASCADE_PREPARED` e `HISTORY_RETENTION` no log de indicadores. O log de publicação de snapshot foi retirado.

## Validação

`HistoryRetentionTests`, `HistoricalAvailabilityTests`, `MinuteAggregationTests`, `PolicyHistoryTests` e `DashboardTests` verificam os contadores, as retenções, consultas após reinício, janelas, regras históricas, idempotência e contrato HTTP. Faça uma medição de carga em PostgreSQL com o volume real antes de reduzir a frequência de consulta da web ou ampliar o inventário.

### Limpeza de pings brutos

O serviço dedicado de limpeza não consulta o menor ou maior horário/ID da tabela inteira.
A cada ciclo captura o `raw_cursor_id` confirmado, e percorre intervalos limitados de IDs em
`ping_sample`; cada transação exclui apenas pings anteriores ao corte de retenção e dentro
do cursor. O andamento em `ping_raw_cleanup_progress` é confirmado atomicamente com o
DELETE. O prefixo definitivamente vazio é preservado entre ciclos, mas registros ainda jovens
são reavaliados nas próximas varreduras, inclusive com medições fora de ordem por ID.
Timeouts reduzem a faixa e o lote, com retentativas limitadas; um ciclo incompleto retoma o
checkpoint confirmado. A limpeza de comprovantes e dos resumos marcados permanece separada.

Em **Configuração → Disponibilidade → Retenção de dados → Limpeza**, configure o intervalo
em minutos, lote de exclusão, faixa de IDs, timeout por consulta, tentativas e espera. A
configuração anterior em horas é convertida automaticamente. O botão Executar limpeza agora
usa as configurações salvas, inicia em segundo plano e não permite execuções simultâneas.
Os eventos `CLEANUP_RAW_STARTED`, `CLEANUP_RAW_SCAN`, `CLEANUP_RAW_BATCH`,
`CLEANUP_RAW_TIMEOUT`, `CLEANUP_RAW_PAUSED`, `CLEANUP_RAW_FAILED` e
`CLEANUP_RAW_FINISHED` permitem acompanhar o resultado no log de indicadores.
