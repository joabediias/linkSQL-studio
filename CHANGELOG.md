# Histórico de versões

## LinkSQL Studio 4.1.0 / LinkSQL JDBC 0.7 — 2026-11-30

### Adicionado

- Motor DuckDB para consultas federadas MySQL elegíveis, com configuração de memória, threads e workspace temporário.
- Modos Calcite, DuckDB e automático, mantendo o roteamento nativo prioritário.
- Diagnóstico de desempenho JDBC por consulta e tabela.
- Testes de regressão e integração com MySQL 5.7.

### Melhorado

- Projeção de colunas e filtros remotos conservadores.
- Transferência com Appender e streaming MySQL, com opção de cursor legado.
- Redução de duplicatas para agregações MIN/MAX elegíveis.
- Limpeza do workspace ao encerrar o ResultSet/conexão.

### Homologação

- SantySQL 5.5.0: consulta federada de clientes em sete origens, 78.903 registros finais, 768 MB e uma thread. Tempo informado de aproximadamente 6 minutos; antes, aproximadamente 17 minutos.
- Os resultados de desempenho dependem do SQL, rede, servidor e dados. Os testes automatizados verificam os cenários cobertos, não equivalência universal de todos os dialetos.

### Limites

- Calcite continua padrão. DuckDB é voltado a consultas federadas MySQL elegíveis.
- Delegação de agregações complexas e transferências paralelas não fazem parte desta versão.
- A versão do JDBC já era 0.7 durante homologação; esta entrega oficializa o pacote sem alterar sua interface.
