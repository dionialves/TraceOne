# Clientes Rádio

A tarefa **Avaliação de Cliente Rádio** do Agendador grava o histórico de
`/clientes/radio`. O painel do AP continua exibindo sua última leitura salva.
Leituras do painel e avaliações manuais não alteram `access_point.last_collected_at`.

## Coleta agendada

A tarefa percorre os APs ativos em sequência. Em cada AP, a primeira leitura
confirma a conexão, define a lista de MACs e permite buscar os logins no IXC em
lote. A indisponibilidade do coletor ICMP não impede a coleta wireless. São feitas 30 rodadas wireless, com cadência alvo de
um segundo e sem sobrepor requisições ao mesmo AP. Em paralelo, o coletor envia
até 30 pings por cliente com um único login e um único IPv4 válido no IXC.

Cada rodada usa uma leitura do AP para todos os clientes que já faziam parte da
lista inicial. Amostras ausentes ou repetidas ficam fora das médias. A coleta
conserva a contagem efetiva e pode ser parcial. A perda é calculada sobre os
resultados ICMP registrados. Sem teste, latência e perda ficam vazias. Se todos
os pacotes medidos expirarem, a perda chega a 100% e a latência fica vazia.

Ao fechar o AP, uma transação grava o cadastro em `radio_client`, uma linha
consolidada por MAC em `radio_collection` e atualiza
`access_point.last_collected_at`. A linha contém métricas wireless, diagnóstico
e ICMP. O último retrato wireless continua em `access_point` para o painel do
equipamento. Uma descoberta bem-sucedida sem clientes também atualiza o horário.
Falha no AP ou na gravação preserva o horário anterior. O Agendador considera
o AP concluído assim que a conexão é confirmada pela primeira leitura, mesmo
com erros de clientes, amostras incompletas, indisponibilidade do ICMP/IXC ou
falha posterior de gravação. Os detalhes e logs registram o que não foi coletado
ou gravado. Apenas APs cuja avaliação não pôde ser iniciada são classificados
como falha; se alguns desses APs falharem, a execução global fica parcial,
e se todos falharem, a execução falha. A interrupção da tarefa continua sendo
registrada separadamente.

O MAC identifica o cadastro e reúne todo o seu histórico. Um login confirmado
pelo IXC atualiza esse cadastro. Coletas sem um login inequívoco preservam o
vínculo atual, inclusive quando ele foi definido manualmente. O vínculo manual
por si só não habilita ping. Na inicialização, o esquema reúne no mesmo cadastro
as coletas antigas do mesmo MAC que estavam separadas por login.

## Atualização do banco existente

1. Faça backup do PostgreSQL. Pause os agendamentos de avaliação de rádio e
   evite exclusões de clientes durante a janela de migração.
2. Pare o TraceOne antes de executar a migração. O script move a tabela
   original para `radio_collection_legacy` e prepara a nova `radio_collection`.
   No DBeaver, abra o arquivo e use **Executar script SQL**. Pelo terminal:

   ```sh
   psql -v ON_ERROR_STOP=1 -d BANCO_TRACEONE -f deploy/sql/migrate-radio-collections.sql
   ```

3. Suba a nova versão e confira Clientes Rádio, o histórico dos clientes identificados e provisórios
   e o painel dos APs. A migração preserva os resumos antigos, incorpora o
   resultado ICMP associado a cada período e cria um registro parcial para grupos
   de observações que nunca tiveram resumo. Amostras brutas individuais e testes
   sem associação a um período ficam nas tabelas antigas até a remoção. O valor
   anterior de `last_collected_at` é preservado até a próxima coleta agendada do AP.
4. Após conferir a migração, execute o comando de remoção. O SQL aborta se
   houver algum resumo ou grupo de observações sem registro migrado.

   ```sh
   psql -v ON_ERROR_STOP=1 -d BANCO_TRACEONE -f deploy/sql/drop-legacy-radio-tables.sql
   ```

5. Reative os agendamentos. Uma instalação nova cria diretamente as tabelas
   usadas pelo fluxo novo.
