package br.com.linksql;

import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import org.apache.calcite.sql.*;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.util.SqlBasicVisitor;
import org.apache.calcite.config.Lex;

/** Experimental: materializa tabelas qualificadas de origens MySQL em disco. */
final class DuckDbFederatedExecutor {
  private static final java.util.logging.Logger LOG = java.util.logging.Logger.getLogger(DuckDbFederatedExecutor.class.getName());
  private DuckDbFederatedExecutor() {}
  record Table(String source, String name) {}

  static List<Table> tables(String sql, Collection<String> aliases) throws SQLException {
    ReadOnlySqlGuard.requireReadOnlySelect(sql);
    Map<String,String> names = new HashMap<>();
    for (String alias : aliases) names.put(alias.toUpperCase(Locale.ROOT), alias);
    Set<Table> tables = new LinkedHashSet<>();
    try {
      SqlNode root = SqlParser.create(sql, SqlParser.config().withLex(Lex.MYSQL)).parseQuery();
      root.accept(new SqlBasicVisitor<Void>() {
        private void from(SqlNode node) {
          if (node == null) return;
          if (node instanceof SqlIdentifier id) {
            if (id.names.size() == 1) return; // CTE; DuckDB valida referências locais.
            if (id.names.size() != 2) throw new IllegalArgumentException("Use CONEXAO.tabela no modo experimental.");
            String source = names.get(id.names.get(0).toUpperCase(Locale.ROOT));
            if (source == null) throw new IllegalArgumentException("Origem desconhecida: " + id.names.get(0));
            tables.add(new Table(source, id.names.get(1)));
          } else if (node instanceof SqlJoin join) {
            from(join.getLeft()); from(join.getRight());
          } else if (node instanceof SqlCall call && call.getKind() == SqlKind.AS) {
            from(call.operand(0));
          } else if (node instanceof SqlCall call && call.getKind().belongsTo(SqlKind.QUERY)) {
            // A visita recursiva normal encontra os SELECTs.
          } else throw new IllegalArgumentException("Expressão FROM não suportada no modo experimental.");
        }
        @Override public Void visit(SqlCall call) {
          if (call instanceof SqlSelect select) from(select.getFrom());
          return super.visit(call);
        }
      });
    } catch (Exception ex) {
      throw new SQLException("Consulta não suportada pelo modo DuckDB experimental: " + ex.getMessage(), ex);
    }
    if (tables.isEmpty()) throw new SQLException("Informe pelo menos uma tabela qualificada.");
    return List.copyOf(tables);
  }

  /** Conservador: qualquer identificador de coluna pode pertencer a qualquer origem.
   * Estrelas em SELECTs sobre CTEs não exigem ler todas as colunas físicas.
   * NATURAL JOIN e estrelas físicas desativam a redução para evitar alterar semântica.
   */
  record Projection(Set<String> names, boolean all) {
    boolean includes(String column) { return all || names.contains(column.toUpperCase(Locale.ROOT)); }
  }

  static Projection projection(String sql) throws SQLException {
    Set<String> columns = new HashSet<>();
    boolean[] all = {false};
    try {
      SqlNode root = SqlParser.create(sql, SqlParser.config().withLex(Lex.MYSQL)).parseQuery();
      root.accept(new SqlBasicVisitor<Void>() {
        private boolean physical(SqlNode node) {
          if (node instanceof SqlIdentifier id) return id.names.size() > 1;
          if (node instanceof SqlJoin join) return physical(join.getLeft()) || physical(join.getRight());
          if (node instanceof SqlCall call && call.getKind() == SqlKind.AS) return physical(call.operand(0));
          return false;
        }
        @Override public Void visit(SqlIdentifier id) {
          if (!id.isStar()) columns.add(id.names.get(id.names.size() - 1).toUpperCase(Locale.ROOT));
          return null;
        }
        @Override public Void visit(SqlCall call) {
          if (call instanceof SqlJoin join && join.isNatural()) all[0] = true;
          if (call instanceof SqlSelect select && physical(select.getFrom())) {
            for (SqlNode item : select.getSelectList()) {
              if (item instanceof SqlIdentifier id && id.isStar()) all[0] = true;
            }
          }
          return super.visit(call);
        }
      });
    } catch (Exception ex) { throw new SQLException("Falha ao analisar projeção DuckDB", ex); }
    return new Projection(Set.copyOf(columns), all[0]);
  }

  /**
   * Pushdown de IS NOT NULL: tabela isolada ou lado preservado de JOIN, com referência qualificada.
   * Uma tabela compartilhada por várias partes da consulta só recebe filtros
   * presentes em todas as suas ocorrências. O SQL local mantém o filtro original.
   */
  static Map<Table, Set<String>> nullFilters(String sql, Collection<String> aliases) throws SQLException {
    return commonFilters(sql, aliases, 0);
  }

  static Map<Table, Set<String>> integerFilters(String sql, Collection<String> aliases) throws SQLException {
    return commonFilters(sql, aliases, 1);
  }

  static Map<Table, Set<String>> asciiFilters(String sql, Collection<String> aliases) throws SQLException {
    return commonFilters(sql, aliases, 2);
  }

  private static Map<Table, Set<String>> commonFilters(String sql, Collection<String> aliases, int mode) throws SQLException {
    Map<String,String> sources = new HashMap<>();
    for (String alias : aliases) sources.put(alias.toUpperCase(Locale.ROOT), alias);
    Map<Table, Set<String>> common = new LinkedHashMap<>();
    try {
      SqlNode root = SqlParser.create(sql, SqlParser.config().withLex(Lex.MYSQL)).parseQuery();
      root.accept(new SqlBasicVisitor<Void>() {
        private Table table(SqlNode node) {
          if (node instanceof SqlCall c && c.getKind() == SqlKind.AS) return table(c.operand(0));
          if (!(node instanceof SqlIdentifier id) || id.names.size() != 2) return null;
          String source = sources.get(id.names.get(0).toUpperCase(Locale.ROOT));
          return source == null ? null : new Table(source, id.names.get(1));
        }
        private void merge(Table t, Set<String> filters) {
          common.merge(t, new HashSet<>(filters), (a,b) -> { a.retainAll(b); return a; });
        }
        // Somente o lado preservado de LEFT/RIGHT JOIN pode receber
        // filtros de WHERE sem alterar o conjunto de linhas do outro lado.
        // Em INNER JOIN ambos os lados podem receber IS NOT NULL qualificado.
        private void visitFrom(SqlNode node, SqlNode where, boolean eligible) {
          if (node instanceof SqlJoin join) {
            var kind = join.getJoinType();
            visitFrom(join.getLeft(), where, eligible && (kind == JoinType.INNER || kind == JoinType.LEFT));
            visitFrom(join.getRight(), where, eligible && (kind == JoinType.INNER || kind == JoinType.RIGHT));
          } else {
            Table t = table(node);
            if (t == null) return;
            String alias = node instanceof SqlCall c && c.getKind() == SqlKind.AS
                && c.operand(1) instanceof SqlIdentifier id ? id.getSimple() : t.name();
            Set<String> filters = new HashSet<>();
            if (eligible) collect(where, alias, filters, false);
            merge(t, filters);
          }
        }
        private void collect(SqlNode node, String alias, Set<String> filters, boolean unqualified) {
          if (!(node instanceof SqlCall c)) return;
          if (c.getKind() == SqlKind.AND) {
            for (SqlNode child : c.getOperandList()) collect(child, alias, filters, unqualified);
          } else if (mode == 1 && c.getKind() == SqlKind.EQUALS) {
            SqlNode left = c.operand(0), right = c.operand(1);
            if (right instanceof SqlIdentifier) { SqlNode swap = left; left = right; right = swap; }
            if (left instanceof SqlIdentifier id && right instanceof SqlNumericLiteral literal
                && literal.isExact() && ((unqualified && id.names.size() == 1)
                || (id.names.size() == 2 && id.names.get(0).equalsIgnoreCase(alias)))) {
              try {
                int value = literal.bigDecimalValue().intValueExact();
                String column = id.names.get(id.names.size()-1).toUpperCase(Locale.ROOT);
                if (!column.contains("=")) filters.add(column + "=" + value);
              } catch (ArithmeticException ignored) { /* apenas inteiros exatos */ }
            }
          } else if (mode == 2 && c.getKind() == SqlKind.EQUALS) {
            SqlNode left = c.operand(0), right = c.operand(1);
            if (right instanceof SqlIdentifier) { SqlNode swap = left; left = right; right = swap; }
            if (left instanceof SqlIdentifier id && right instanceof SqlCharStringLiteral literal
                && ((unqualified && id.names.size() == 1)
                || (id.names.size() == 2 && id.names.get(0).equalsIgnoreCase(alias)))) {
              String value = literal.getNlsString().getValue();
              String column = id.names.get(id.names.size()-1).toUpperCase(Locale.ROOT);
              if (!column.contains("=") && value.matches("[A-Za-z0-9]{1,32}"))
                filters.add(column + "=" + value);
            }
          } else if (mode == 0 && c.getKind() == SqlKind.IS_NOT_NULL && c.operand(0) instanceof SqlIdentifier id) {
            if ((unqualified && id.names.size() == 1) || (id.names.size() == 2 && id.names.get(0).equalsIgnoreCase(alias)))
              filters.add(id.names.get(id.names.size()-1).toUpperCase(Locale.ROOT));
          }
        }
        @Override public Void visit(SqlCall call) {
          if (call instanceof SqlSelect select) {
            SqlNode from = select.getFrom();
            Table t = table(from);
            if (t != null) {
              String alias = from instanceof SqlCall c && c.getKind() == SqlKind.AS
                  && c.operand(1) instanceof SqlIdentifier id ? id.getSimple() : t.name();
              Set<String> filters = new HashSet<>();
              collect(select.getWhere(), alias, filters, true);
              merge(t, filters);
            } else visitFrom(from, select.getWhere(), true);
          }
          return super.visit(call);
        }
      });
    } catch (Exception ex) { throw new SQLException("Falha ao analisar filtros DuckDB", ex); }
    for (Table a : common.keySet()) for (Table b : common.keySet())
      if (!a.equals(b) && a.source().equalsIgnoreCase(b.source()) && a.name().equalsIgnoreCase(b.name())) {
        common.get(a).clear(); common.get(b).clear();
      }
    return common;
  }

  /** Redução de duplicatas para agregações insensíveis à multiplicidade.
   * Só uma ocorrência física, SELECT simples, sem predicados ou modificadores.
   * A agregação original continua no DuckDB.
   */
  static Set<Table> duplicateInsensitiveTables(String sql, Collection<String> aliases) throws SQLException {
    Map<String,String> sources = new HashMap<>();
    for (String alias : aliases) sources.put(alias.toUpperCase(Locale.ROOT), alias);
    Map<Table,Integer> occurrences = new HashMap<>();
    Set<Table> candidates = new HashSet<>();
    try {
      SqlNode root = SqlParser.create(sql, SqlParser.config().withLex(Lex.MYSQL)).parseQuery();
      // Limitar a ramos diretos de UNION ALL, sem subconsultas correlacionadas.
      List<SqlNode> branches = new ArrayList<>();
      java.util.function.Consumer<SqlNode> flatten = new java.util.function.Consumer<>() {
        public void accept(SqlNode node) {
          if (node instanceof SqlCall c && c.getKind() == SqlKind.UNION
              && c.getOperator() instanceof SqlSetOperator op && op.isAll())
            for (SqlNode child : c.getOperandList()) accept(child);
          else branches.add(node);
        }
      };
      flatten.accept(root);
      for (SqlNode node : branches) {
        if (!(node instanceof SqlSelect select)) return Set.of();
        SqlNode from = select.getFrom();
        if (!(from instanceof SqlIdentifier id) || id.names.size()!=2) return Set.of();
        String source = sources.get(id.names.get(0).toUpperCase(Locale.ROOT));
        if (source == null) return Set.of();
        Table table = new Table(source, id.names.get(1));
        occurrences.merge(table, 1, Integer::sum);
        if (select.getWhere()!=null || (select.getGroup()!=null && !select.getGroup().isEmpty()) || select.getHaving()!=null
            || (select.getOrderList()!=null && !select.getOrderList().isEmpty()) || select.getOffset()!=null || select.getFetch()!=null
            || (select.getWindowList()!=null && !select.getWindowList().isEmpty())) return Set.of();
        boolean eligible = !select.getSelectList().isEmpty();
        for (SqlNode item : select.getSelectList()) {
          if (item instanceof SqlCall a && a.getKind()==SqlKind.AS) item=a.operand(0);
          if (!(item instanceof SqlCall c)
              || (!c.getOperator().getName().equalsIgnoreCase("MIN") && !c.getOperator().getName().equalsIgnoreCase("MAX"))
              || c.operandCount()!=1 || !(c.operand(0) instanceof SqlIdentifier col)
              || col.isStar() || col.names.size()!=1) { eligible=false; break; }
        }
        if (!eligible) return Set.of();
        candidates.add(table);
      }
    } catch (Exception ex) { return Set.of(); }
    candidates.removeIf(t -> occurrences.getOrDefault(t,0)!=1);
    for (Table t : List.copyOf(candidates))
      if (occurrences.keySet().stream().anyMatch(o -> !o.equals(t)
          && o.source().equalsIgnoreCase(t.source()) && o.name().equalsIgnoreCase(t.name()))) candidates.remove(t);
    return Set.copyOf(candidates);
  }

  static boolean numericReductionEligible(Statement st, Table table, Projection projection) throws SQLException {
    if (projection.all()) return false;
    int count = 0;
    try (ResultSet empty = st.executeQuery("SELECT * FROM " + mysqlIdentifier(table.name()) + " WHERE 1=0")) {
      ResultSetMetaData meta = empty.getMetaData();
      for (int i=1; i<=meta.getColumnCount(); i++) {
        if (!projection.includes(meta.getColumnName(i))) continue;
        count++;
        int type = meta.getColumnType(i);
        if (!meta.isSigned(i) || !(type == Types.TINYINT || type == Types.SMALLINT
            || type == Types.INTEGER || type == Types.BIGINT)) return false;
      }
    }
    return count > 0;
  }

  private static String mysqlIdentifier(String name) { return "`" + name.replace("`", "``") + "`"; }

  static String remoteSql(Statement st, Table table, Projection projection) throws SQLException {
    String name = mysqlIdentifier(table.name());
    return remoteSql(st, table, projection, Set.of());
  }

  static String remoteSql(Statement st, Table table, Projection projection, Set<String> filters) throws SQLException {
    return remoteSql(st, table, projection, filters, Set.of());
  }

  static String remoteSql(Statement st, Table table, Projection projection, Set<String> filters,
      Set<String> integers) throws SQLException {
    return remoteSql(st, table, projection, filters, integers, Set.of());
  }

  static String remoteSql(Statement st, Table table, Projection projection, Set<String> filters,
      Set<String> integers, Set<String> ascii) throws SQLException {
    String name = mysqlIdentifier(table.name());
    if (projection.all() && filters.isEmpty() && integers.isEmpty() && ascii.isEmpty()) return "SELECT * FROM " + name;
    List<String> selected = new ArrayList<>();
    String first = null;
    List<String> predicates = new ArrayList<>();
    try (ResultSet empty = st.executeQuery("SELECT * FROM " + name + " WHERE 1=0")) {
      ResultSetMetaData meta = empty.getMetaData();
      for (int i = 1; i <= meta.getColumnCount(); i++) {
        String column = meta.getColumnName(i);
        if (first == null) first = column;
        if (projection.includes(column)) selected.add(mysqlIdentifier(column));
        // Não delegar datas: o driver pode converter datas zeradas em NULL.
        int type = meta.getColumnType(i);
        if (filters.contains(column.toUpperCase(Locale.ROOT)) && type != Types.DATE
            && type != Types.TIMESTAMP && type != Types.TIME && type != Types.TIMESTAMP_WITH_TIMEZONE)
          predicates.add(mysqlIdentifier(column) + " IS NOT NULL");
        // Comparação remota deliberadamente mais ampla: a conversão para UTF8
        // e o RTRIM permitem espaços finais que o driver pode retirar de CHAR.
        // O predicado original permanece no SQL local. Não usar em binários,
        // ENUM/SET ou tipos sujeitos a conversão não textual.
        String typeName = meta.getColumnTypeName(i);
        if ((type == Types.CHAR || type == Types.VARCHAR)
            && (typeName.equalsIgnoreCase("CHAR") || typeName.equalsIgnoreCase("VARCHAR"))) {
          for (String predicate : ascii) {
            int separator = predicate.lastIndexOf('=');
            if (separator > 0 && predicate.substring(0, separator).equals(column.toUpperCase(Locale.ROOT))) {
              String value = predicate.substring(separator+1);
              if (value.matches("[A-Za-z0-9]{1,32}"))
                predicates.add("RTRIM(CONVERT(" + mysqlIdentifier(column)
                    + " USING utf8mb4)) COLLATE utf8mb4_bin = '" + value + "'");
            }
          }
        }
        // Somente tipos inteiros com sinal e representação local equivalente.
        // BIT, booleanos, texto, decimais e inteiros sem sinal ficam no DuckDB.
        if (meta.isSigned(i) && (type == Types.TINYINT || type == Types.SMALLINT
            || type == Types.INTEGER || type == Types.BIGINT)) {
          for (String predicate : integers) {
            int separator = predicate.lastIndexOf('=');
            if (separator > 0 && predicate.substring(0, separator).equals(column.toUpperCase(Locale.ROOT)))
              predicates.add(mysqlIdentifier(column) + " = " + Integer.parseInt(predicate.substring(separator+1)));
          }
        }
      }
    }
    // COUNT(*) e SELECT constante precisam preservar a cardinalidade da origem.
    if (selected.isEmpty() && first != null) selected.add(mysqlIdentifier(first));
    String query = projection.all() || selected.isEmpty() ? "SELECT * FROM " + name
        : "SELECT " + String.join(", ", selected) + " FROM " + name;
    return predicates.isEmpty() ? query : query + " WHERE " + String.join(" AND ", predicates);
  }

  static DuckDbWorkspace prepare(String sql, SqlConnectionRegistry registry, Path parent,
      int memoryMb, int threads, BooleanSupplier cancelled) throws Exception {
    return prepare(sql, registry, parent, memoryMb, threads, cancelled, st -> {});
  }

  static DuckDbWorkspace prepare(String sql, SqlConnectionRegistry registry, Path parent,
      int memoryMb, int threads, BooleanSupplier cancelled, java.util.function.Consumer<Statement> active) throws Exception {
    return prepare(sql, registry, parent, memoryMb, threads, cancelled, active, message -> {});
  }

  static DuckDbWorkspace prepare(String sql, SqlConnectionRegistry registry, Path parent,
      int memoryMb, int threads, BooleanSupplier cancelled, java.util.function.Consumer<Statement> active,
      java.util.function.Consumer<String> progress) throws Exception {
    List<Table> tables = tables(sql, registry.mysqlSourceNames());
    Projection projection = projection(sql);
    Map<Table, Set<String>> filters = nullFilters(sql, registry.mysqlSourceNames());
    Map<Table, Set<String>> integers = integerFilters(sql, registry.mysqlSourceNames());
    Map<Table, Set<String>> ascii = asciiFilters(sql, registry.mysqlSourceNames());
    Set<Table> reductions = duplicateInsensitiveTables(sql, registry.mysqlSourceNames());
    DuckDbWorkspace workspace = DuckDbWorkspace.open(parent, memoryMb, threads);
    try {
      boolean cursorFetch = Boolean.getBoolean("linksql.duckdb.mysql.cursor");
      progress.accept("DuckDB: leitura MySQL=" + (cursorFetch ? "cursor" : "streaming"));
      int ordinal = 0;
      for (Table table : tables) {
        long started = System.nanoTime();
        int position = ++ordinal;
        String stage = "DuckDB: transferindo " + position + "/" + tables.size() + " — " + table.source() + "." + table.name();
        LOG.info(stage);
        progress.accept(stage);
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
          throw new java.util.concurrent.CancellationException("Consulta cancelada");
        try (Connection remote = new FederatedStreamingDataSource(registry.source(table.source()),
                 SqlDatabaseType.MYSQL).getConnection();
             Statement st = remote.createStatement(ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
          active.accept(st);
          if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
          long connected = System.nanoTime();
          String remoteQuery = remoteSql(st, table, projection, filters.getOrDefault(table, Set.of()), integers.getOrDefault(table, Set.of()), ascii.getOrDefault(table, Set.of()));
          if (reductions.contains(table) && numericReductionEligible(st, table, projection)) {
            remoteQuery = "SELECT DISTINCT " + remoteQuery.substring("SELECT ".length());
            progress.accept("DuckDB: redução remota de duplicatas para MIN/MAX — " + table.source() + "." + table.name());
          }
          // Metadados já foram consumidos. O modo streaming do Connector/J
          // evita materialização do cursor no MySQL e rodadas de FETCH por lote.
          // Somente DuckDB: Calcite e roteamento nativo mantêm sua configuração.
          if (!cursorFetch) st.setFetchSize(Integer.MIN_VALUE);
          try (ResultSet rows = st.executeQuery(remoteQuery)) {
            long ready = System.nanoTime();
            long count = DuckDbTableTransfer.copy(rows, workspace.connection(), table.source(), table.name(), cancelled);
            String detail = String.format(java.util.Locale.ROOT,
                "DuckDB %s.%s: %d linhas | conexão %.2fs | consulta remota %.2fs | transferência %.2fs",
                table.source(), table.name(), count, (connected-started)/1e9,
                (ready-connected)/1e9, (System.nanoTime()-ready)/1e9);
            LOG.info(detail);
            progress.accept(detail);
          } finally { active.accept(null); }
        } catch (SQLException ex) {
          throw registry.connectionFailure(table.source(), "preparação DuckDB: " + table.name(), ex);
        }
      }
      progress.accept("DuckDB: preparação concluída; executando SQL local");
      return workspace;
    } catch (Exception | Error ex) {
      try { workspace.close(); } catch (Exception close) { ex.addSuppressed(close); }
      throw ex;
    }
  }
}
