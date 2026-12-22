package equ.clt.handler.eqs;

import com.google.common.base.Throwables;
import equ.api.*;
import equ.api.cashregister.*;
import equ.api.stoplist.StopListInfo;
import equ.clt.EquipmentServer;
import equ.clt.handler.DefaultCashRegisterHandler;
import equ.clt.handler.HandlerUtils;
import lsfusion.base.BaseUtils;
import lsfusion.base.Pair;
import org.apache.commons.lang3.StringUtils;
import org.json.JSONObject;
import org.springframework.context.support.FileSystemXmlApplicationContext;

import java.math.BigDecimal;
import java.sql.*;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static equ.clt.EquipmentServer.*;
import static equ.clt.handler.HandlerUtils.*;

public class EQSHandler extends DefaultCashRegisterHandler<EQSSalesBatch, CashDocumentBatch> {

    private static String logPrefix = "EQS: ";

    private FileSystemXmlApplicationContext springContext;

    //кэш касс из последнего prereadFiles: нужен в requestSucceededSoftCheckInfo для connectionString'ов и групп оборудования
    private List<CashRegisterInfo> cashRegisterInfoList = new ArrayList<>();

    public EQSHandler(FileSystemXmlApplicationContext springContext) {
        this.springContext = springContext;
    }

    public String getGroupId(TransactionCashRegisterInfo transactionInfo) {
        String groupId = null;
        for (CashRegisterInfo cashRegister : transactionInfo.machineryInfoList) {
            if (cashRegister.directory != null) {
                groupId = cashRegister.directory;
            }
        }
        return "eqs" + groupId;
    }

    @Override
    public Map<Long, SendTransactionBatch> sendTransaction(List<TransactionCashRegisterInfo> transactionList) {

        Map<Long, SendTransactionBatch> sendTransactionBatchMap = new HashMap<>();

        if (transactionList != null) {

            EQSSettings eqsSettings = springContext.containsBean("eqsSettings") ? (EQSSettings) springContext.getBean("eqsSettings") : null;
            boolean appendBarcode = eqsSettings != null && eqsSettings.getAppendBarcode() != null && eqsSettings.getAppendBarcode();
            boolean skipIdDepartmentStore = eqsSettings != null && eqsSettings.getSkipIdDepartmentStore() != null && eqsSettings.getSkipIdDepartmentStore();
            List<String> forceIdDepartmentStoresList = eqsSettings != null ? eqsSettings.getForceIdDepartmentStoresList() : null;

            for (TransactionCashRegisterInfo transaction : transactionList) {

                skipIdDepartmentStore = skipIdDepartmentStore && (forceIdDepartmentStoresList == null || !forceIdDepartmentStoresList.contains(transaction.idDepartmentStoreGroupCashRegister));

                String directory = null;
                for (CashRegisterInfo cashRegister : transaction.machineryInfoList) {
                    if (cashRegister.directory != null) {
                        directory = cashRegister.directory;
                    }
                }
                EQSConnectionString params = new EQSConnectionString(directory);

                if (params.connectionString == null) {
                    processTransactionLogger.error(logPrefix + "No connectionString in EQSSettings found");
                } else {
                    processTransactionLogger.info(String.format(logPrefix + "connecting to %s", params.connectionString));

                    Exception exception = null;
                    try(Connection conn = DriverManager.getConnection(params.connectionString, params.user, params.password)) {
                        processTransactionLogger.info(String.format(logPrefix + "transaction %s, table plu", transaction.id));
                        exportItems(conn, transaction, appendBarcode, skipIdDepartmentStore);
                    } catch (Exception e) {
                        exception = e;
                    }
                    sendTransactionBatchMap.put(transaction.id, new SendTransactionBatch(exception));
                }
            }
        }
        return sendTransactionBatchMap;
    }

    private void exportItems(Connection conn, TransactionCashRegisterInfo transaction, boolean appendBarcode, boolean skipIdDepartmentStore) throws SQLException {
        
        if (transaction.itemsList != null) {
    
            EQSSettings eqsSettings = springContext.containsBean("eqsSettings") ? (EQSSettings) springContext.getBean("eqsSettings") : null;
            boolean skipLotType = eqsSettings != null && eqsSettings.getSkipLotType() != null && eqsSettings.getSkipLotType();
            
            PreparedStatement ps = null;
            try {
                if(transaction.snapshot) {
                    conn.setAutoCommit(true);
                    Statement truncateStatement = conn.createStatement();
                    if(skipIdDepartmentStore) {
                        truncateStatement.execute("TRUNCATE plu");
                    } else {
                        if (transaction.idDepartmentStoreGroupCashRegister != null)
                            truncateStatement.execute("DELETE FROM plu WHERE store='" + transaction.idDepartmentStoreGroupCashRegister + "'");
                    }
                }
                conn.setAutoCommit(false);
                
                String sql;
                
                if (skipLotType) {
                    sql =
                            "INSERT INTO plu (store, barcode, art, description, department, grp, flags, price, exp, weight, piece, text, energvalue, qty, cancelled, updecr, updscale)" +
                                    " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE" +
                                    " description=VALUES(description), department=VALUES(department), grp=VALUES(grp), flags=VALUES(flags)," +
                                    " price=VALUES(price), exp=VALUES(exp), weight=VALUES(weight), piece=VALUES(piece), text=VALUES(text)," +
                                    " energvalue=VALUES(energvalue), qty=VALUES(qty), cancelled=VALUES(cancelled), updecr=VALUES(updecr), updscale=VALUES(updscale)";
                }
                else {
                    sql =
                            "INSERT INTO plu (store, barcode, art, description, department, grp, flags, price, exp, weight, piece, text, energvalue, qty, cancelled, updecr, updscale, lottype)" +
                                    " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE" +
                                    " description=VALUES(description), department=VALUES(department), grp=VALUES(grp), flags=VALUES(flags)," +
                                    " price=VALUES(price), exp=VALUES(exp), weight=VALUES(weight), piece=VALUES(piece), text=VALUES(text)," +
                                    " energvalue=VALUES(energvalue), qty=VALUES(qty), lottype=VALUES(lottype), cancelled=VALUES(cancelled), updecr=VALUES(updecr), updscale=VALUES(updscale)";
                }
                
                ps = conn.prepareStatement(sql);

                for (CashRegisterItem item : transaction.itemsList) {
                    String[] splittedDescription = item.description != null ? item.description.split("@@") : null;
                    String composition = splittedDescription != null ? splittedDescription[0] : null;
                    String energValue = splittedDescription != null && splittedDescription.length > 1 ? splittedDescription[1] : null;

                    ps.setString(1, skipIdDepartmentStore ? "" : trim(transaction.idDepartmentStoreGroupCashRegister, 10)); //store, код торговой точки
                    ps.setString(2, removeCheckDigitFromBarcode(trim(item.idBarcode, 20), appendBarcode)); //barcode, Штрихкод товара
                    ps.setString(3, trim(item.idItem, 20)); //art, Артикул
                    ps.setString(4, trim(item.name, 50)); //description, Наименование товара
                    ps.setInt(5, 1); //department, Номер отдела
                    ps.setString(6, trim(item.idItemGroup, 10)); //grp, Код группы товара
    
                    String lotType = null;
                    JSONObject extraInfo = item.extraInfo != null && !item.extraInfo.isEmpty() ? new JSONObject(item.extraInfo) : null;
                    if (extraInfo != null) {
                        List<String> lots = new ArrayList<>();
                        if (extraInfo.has("lottype"))
                            lots.add("lot");
                        if (extraInfo.has("ukz"))
                            lots.add("ukz");
                        lotType = String.join(",", lots);
                    }
                    
                    //если lsf flag 16 не установлен, то пишем флаг 32
                    long flags = (item.flags != null && ((item.flags & 16) == 0) ? 32 : 0) + (item.splitItem ? 1 : 0);
                    
                    BitSet bitsFlags = BitSet.valueOf(new long[]{flags});
                    
                    if (!StringUtils.isEmpty(lotType))
                        bitsFlags.set(3);
    
                    if (!bitsFlags.isEmpty())
                        flags = bitsFlags.toLongArray()[0];
                    
                    ps.setLong(7, flags);  //flags, Флаги - бит 0 - разрешение дробного количества
                    ps.setBigDecimal(8, item.price == null ? BigDecimal.ZERO : item.price); //price, Цена товара
                    ps.setDate(9, localDateToSqlDate(item.expiryDate)); //exp, Срок годности
                    ps.setInt(10, item.passScalesItem ? 1 : 0); //weight, Флаг весового товара (1 – весовой, 0 – нет)
                    ps.setInt(11, item.splitItem ? 0 : 1); //weight, Флаг штучного товара (1 – штучный, 0 – нет)
                    ps.setString(12, composition); //text, Текст состава
                    ps.setString(13, energValue); //energvalue, Энергетическая ценность
                    ps.setBigDecimal(14, item.balance == null ? BigDecimal.ZERO : item.balance); //quantity, остаток
                    ps.setInt(15, 0); //cancelled, Флаг блокировки товара. 1 – заблокирован, 0 – нет
                    ps.setLong(16, 9223372036854775807L); //UpdEcr, Флаг обновления* КСА
                    ps.setLong(17, 9223372036854775807L); //UpdScale, Флаг обновления* весов
                    if (!skipLotType)
                        ps.setString(18, lotType);
                    ps.addBatch();
                }

                ps.executeBatch();
                conn.commit();
            } catch (Exception e) {
                throw Throwables.propagate(e);
            } finally {
                if (ps != null)
                    ps.close();
            }
        }
    }
    
    @Override
    public Pair<String, Set<String>> sendStopListInfo(StopListInfo stopListInfo, Set<MachineryInfo> machinerySet) {
        if (!stopListInfo.exclude) {

            EQSSettings eqsSettings = springContext.containsBean("eqsSettings") ? (EQSSettings) springContext.getBean("eqsSettings") : null;
            boolean appendBarcode = eqsSettings != null && eqsSettings.getAppendBarcode() != null && eqsSettings.getAppendBarcode();

            for (String directory : HandlerUtils.getDirectorySet(machinerySet)) {

                EQSConnectionString params = new EQSConnectionString(directory);

                if (params.connectionString != null) {
                    Connection conn = null;
                    PreparedStatement ps = null;
                    try {
                        processStopListLogger.info(String.format(logPrefix + "connecting to %s", params.connectionString));
                        conn = DriverManager.getConnection(params.connectionString, params.user, params.password);

                        conn.setAutoCommit(false);
                        processStopListLogger.info(logPrefix + "executing stopLists, table pricelist_var");

                        ps = conn.prepareStatement(
                                "INSERT INTO plu (store, barcode, art, cancelled, updecr, updscale)" +
                                        " VALUES (?, ?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE" +
                                        " cancelled=VALUES(cancelled), updecr=VALUES(updecr), updscale=VALUES(updscale)");
                        for (ItemInfo item : stopListInfo.stopListItemMap.values()) {
                            if (item.idBarcode != null) {
                                for (String idStock : stopListInfo.idStockSet) {
                                    ps.setString(1, trim(idStock, 10)); //store, код торговой точки
                                    ps.setString(2, removeCheckDigitFromBarcode(trim(item.idBarcode, 20), appendBarcode)); //barcode, Штрихкод товара
                                    ps.setString(3, trim(item.idItem, 20)); //art, Артикул
                                    ps.setInt(4, stopListInfo.exclude ? 0 : 1); //cancelled, Флаг блокировки товара. 1 – заблокирован, 0 – нет
                                    ps.setLong(5, 9223372036854775807L); //UpdEcr, Флаг обновления* КСА
                                    ps.setLong(6, 9223372036854775807L); //UpdScale, Флаг обновления* весов
                                    ps.addBatch();
                                }
                            }
                        }
                        ps.executeBatch();
                        conn.commit();

                    } catch (Exception e) {
                        processStopListLogger.error(logPrefix, e);
                    } finally {
                        try {
                            if (ps != null)
                                ps.close();
                            if (conn != null)
                                conn.close();
                        } catch (SQLException e) {
                            processStopListLogger.error(logPrefix, e);
                        }
                    }
                }
            }
        }
        return null;
    }

    @Override
    public void sendDiscountCardList(List<DiscountCard> discountCardList, RequestExchange requestExchange) {
        EQSSettings eqsSettings = springContext.containsBean("eqsSettings") ? (EQSSettings) springContext.getBean("eqsSettings") : null;
        int discountCardThreadCount = eqsSettings != null ? eqsSettings.getDiscountCardThreadCount() : 0;
        boolean skipIdDepartmentStore = eqsSettings != null && eqsSettings.getSkipIdDepartmentStore() != null && eqsSettings.getSkipIdDepartmentStore();
        List<String> forceIdDepartmentStoresList = eqsSettings != null ? eqsSettings.getForceIdDepartmentStoresList() : null;
        skipIdDepartmentStore = skipIdDepartmentStore && (forceIdDepartmentStoresList == null || !forceIdDepartmentStoresList.contains(requestExchange.idStock));

        Collection<Callable<Exception>> taskList = new ArrayList<>();
        for (String directory : getDirectorySet(requestExchange)) {
            taskList.add(new SendDiscountCardsTask(discountCardList, directory, skipIdDepartmentStore ? "" : requestExchange.idStock));
        }

        if (!taskList.isEmpty()) {
            ExecutorService singleTransactionExecutor = EquipmentServer.getFixedThreadPool(discountCardThreadCount > 0 ? discountCardThreadCount : taskList.size(), "EQSSendDiscountCards");
            try {
                List<Future<Exception>> threadResults = singleTransactionExecutor.invokeAll(taskList);
                for (Future<Exception> threadResult : threadResults) {
                    if (threadResult.get() != null) {
                        throw threadResult.get();
                    }
                }
            } catch (Exception e) {
                throw Throwables.propagate(e);
            } finally {
                singleTransactionExecutor.shutdown();
            }

        }
    }

    class SendDiscountCardsTask implements Callable<Exception> {
        List<DiscountCard> discountCardList;
        String directory;
        String idDepartmentStore;

        public SendDiscountCardsTask(List<DiscountCard> discountCardList, String directory, String idDepartmentStore) {
            this.discountCardList = discountCardList;
            this.directory = directory;
            this.idDepartmentStore = idDepartmentStore;
        }

        @Override
        public Exception call() {
            EQSConnectionString params = new EQSConnectionString(directory);

            if (params.connectionString != null) {
                Connection conn = null;
                PreparedStatement ps = null;
                try {
                    machineryExchangeLogger.info(String.format(logPrefix + "connecting to %s", params.connectionString));
                    conn = DriverManager.getConnection(params.connectionString, params.user, params.password);
                    conn.setAutoCommit(false);

                    ps = conn.prepareStatement(
                            "INSERT INTO customers (code, description, discount, store, updecr)" +
                                    " VALUES (?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE" +
                                    " description=VALUES(description), discount=VALUES(discount), updecr=VALUES(updecr)");

                    int count = 0;
                    for (DiscountCard card : discountCardList) {
                        if (card.numberDiscountCard != null) {
                            ps.setString(1, trim(card.numberDiscountCard, 20)); //code
                            String name = (card.lastNameContact == null ? "" : (card.lastNameContact + " "))
                                    + (card.firstNameContact == null ? "" : (card.firstNameContact + " "))
                                    + (card.middleNameContact == null ? "" : card.middleNameContact);
                            ps.setString(2, trim(name, 50)); //description
                            ps.setInt(3, card.percentDiscountCard == null ? 0 : -card.percentDiscountCard.intValue()); //discount
                            ps.setString(4, trim(idDepartmentStore, 10)); //store, код торговой точки;
                            ps.setLong(5, 9223372036854775807L); //UpdEcr, Флаг обновления* КСА
                            ps.addBatch();
                            count++;
                        }
                    }
                    ps.executeBatch();
                    conn.commit();
                    machineryExchangeLogger.info(String.format(logPrefix + "finished %s cards to %s", count, params.connectionString));

                } catch (Exception e) {
                    machineryExchangeLogger.error(logPrefix, e);
                    return e;
                } finally {
                    try {
                        if (ps != null)
                            ps.close();
                        if (conn != null)
                            conn.close();
                    } catch (SQLException e) {
                        machineryExchangeLogger.error(logPrefix, e);
                    }
                }
            }
            return null;
        }
    }

    @Override
    public EQSSalesBatch readSalesInfo(String directory, List<CashRegisterInfo> cashRegisterInfoList) {

        EQSSalesBatch salesBatch = null;

        Map<Integer, CashRegisterInfo> machineryMap = new HashMap<>();
        for (CashRegisterInfo c : cashRegisterInfoList) {
            if (fitHandler(c)) {
                if (c.number != null && c.numberGroup != null && c.directory != null && c.directory.equals(directory))
                    machineryMap.put(c.number, c);
            }
        }

        try {

            EQSConnectionString params = new EQSConnectionString(directory);

            if (params.connectionString == null) {
                sendSalesLogger.error(logPrefix + "No connectionString in EQSSettings found");
            } else {

                sendSalesLogger.info(String.format(logPrefix + "connecting to %s", params.connectionString));
                try (Connection conn = DriverManager.getConnection(params.connectionString, params.user, params.password)) {
                    sendSalesLogger.info(String.format(logPrefix + "connected to %s", params.connectionString));
                    salesBatch = readSalesInfoFromSQL(conn, machineryMap, params.connectionString, directory);
                }
            }
        } catch (Exception e) {
            throw Throwables.propagate(e);
        }
        return salesBatch;
    }

    private EQSSalesBatch readSalesInfoFromSQL(Connection conn, Map<Integer, CashRegisterInfo> machineryMap, String connectionString, String directory) {

        List<SalesInfo> salesInfoList = new ArrayList<>();

        EQSSettings eqsSettings = springContext.containsBean("eqsSettings") ? (EQSSettings) springContext.getBean("eqsSettings") : null;
        boolean appendBarcode = eqsSettings != null && eqsSettings.getAppendBarcode() != null && eqsSettings.getAppendBarcode();
        String giftCardRegexp = eqsSettings != null ? eqsSettings.getGiftCardRegexp() : null;
        Set<Integer> customPayments = eqsSettings == null ? new HashSet<>() : parsePayments(eqsSettings.getCustomPayments());

        Set<Integer> readRecordSet = new HashSet<>();

        try(Statement statement = conn.createStatement()) {
            //sql_no_cache is workaround of the bug: https://bugs.mysql.com/bug.php?id=31353
            String query = "SELECT sql_no_cache type, ecr, doc, barcode, code, qty, price, amount, discount, department, flags, date, id," +
                    " zreport, payment, customer, `change`, pdiscount, operator FROM history WHERE new = 1 ORDER BY ecr, id";
            ResultSet rs = statement.executeQuery(query);

            sendSalesLogger.info(logPrefix + "readSales query executed");

            int position = 0;
            List<SalesInfo> currentSalesInfoList = new ArrayList<>();
            Map<String, List<SalesInfo>> saleReturnMap = new HashMap<>();
            Set<Integer> currentReadRecordSet = new HashSet<>();

            List<Payment> payments = new ArrayList<>();
            BigDecimal sumCash = null;
            BigDecimal sumCard = null;
            BigDecimal sumGiftCard = null;

            while (rs.next()) {

                Integer id = rs.getInt(13);
                Integer type = rs.getInt(1); //type, Тип операции: 1. 2. Закрытие смены 3. Внесение 4. Выдача 5. Открытие чека 6. Регистрация 7. Оплата 8. Закрытие чека

                LocalDate dateReceipt = sqlDateToLocalDate(rs.getDate(12)); // r.date
                if(dateReceipt == null) {
                    //записи без даты считаем некорректными
                    readRecordSet.add(id);
                } else {
                    Time timeReceipt = rs.getTime(12); //r.date
                    String numberZReport = rs.getString(14); //zReport
                    Integer numberReceipt = rs.getInt(3); //doc, Номер чека
                    if (numberZReport != null && numberZReport.trim().equals("0")) {
                        numberReceipt = numberReceipt * 10000 + timeReceipt.getHours() * 100 + timeReceipt.getMinutes();
                    }
                    switch (type) {
                        case 1: //Открытие смены
                        case 2: //Закрытие смены
                        case 3: //Внесение
                        case 4: //Выдача
                            readRecordSet.add(id);
                            break;
                        case 5: //Открытие чека
                            position = 0;
                            currentSalesInfoList = new ArrayList<>();
                            currentReadRecordSet = new HashSet<>();
                            saleReturnMap = new HashMap<>();
                            currentReadRecordSet.add(id);
                            break;
                        case 6: //Регистрация
                            currentReadRecordSet.add(id);
                            
                            String idSection = rs.getString(10); //department, Номер отдела
                            String idBarcode = appendCheckDigitToBarcode(rs.getString(4), 5, appendBarcode); //barcode, Штрихкод товара
                            
                            if (StringUtils.isEmpty(idBarcode) && (StringUtils.isEmpty(idSection) || Objects.equals(idSection, "0")))
                                break;

                            position++;

                            Integer cash_id = rs.getInt(2); //ecr, Номер КСА

                            CashRegisterInfo cashRegister = machineryMap.get(cash_id);
                            Integer nppGroupMachinery = cashRegister == null ? null : cashRegister.numberGroup;

                            String idItem = String.valueOf(rs.getLong(5)); //code, Код товара
                            BigDecimal totalQuantity = rs.getBigDecimal(6); //qty, Количество
                            BigDecimal price = rs.getBigDecimal(7); //price, Цена
                            BigDecimal sum = rs.getBigDecimal(8); //amount, Сумма
                            BigDecimal discountPercent = HandlerUtils.safeAbs(rs.getBigDecimal(18)); //pdiscount, % скидки/наценки
                            if (discountPercent != null && discountPercent.compareTo(BigDecimal.ZERO) == 0)
                                discountPercent = null;
                            BigDecimal discountSum = HandlerUtils.safeAbs(rs.getBigDecimal(9)); //discount, Сумма скидки/наценки
                            sum = HandlerUtils.safeAdd(sum, rs.getBigDecimal(9)); //discountSum is negative

                            Integer flags = rs.getInt(11); //flags, Флаги: bit 0 - Возврат bit 1 - Скидка/Наценка (при любой скидке этот бит всегда = 1) bit 2 - Сторнирование/Коррекция
                            //0 - продажа, 1 - возврат, 4 - возврат со сторнированием/коррекцией

                            //тут порядок обратный
                            //boolean isSale = !getBit(flags, 2);
                            //boolean isReturn = getBit(flags, 2);

                            String discountCard = trim(rs.getString(16), null, 18); //r.customer
                            if (discountCard != null && discountCard.isEmpty())
                                discountCard = null;

                            boolean isGiftCard = false;
                            if (giftCardRegexp != null && idBarcode != null) {
                                Pattern pattern = Pattern.compile(giftCardRegexp);
                                Matcher matcher = pattern.matcher(idBarcode);
                                isGiftCard = matcher.matches();
                            }

                            boolean isReturnGiftCard = isGiftCard && totalQuantity != null && totalQuantity.compareTo(BigDecimal.ZERO) < 0;

                            boolean isDiscountCard = getBit(flags, 4);
                            boolean discountCardRecord = (idBarcode == null || idBarcode.isEmpty()) && isDiscountCard;
                            if(discountCardRecord) {
                                for (SalesInfo s : currentSalesInfoList) {
                                    if (s.seriesNumberDiscountCard == null) {
                                        s.seriesNumberDiscountCard = discountCard;
                                    }
                                }
                            }
                            boolean isDiscount = getBit(flags, 1);
                            boolean discountRecord = (idBarcode == null || idBarcode.isEmpty()) && isDiscount;
                            if (discountRecord) {

                                BigDecimal totalSum = BigDecimal.ZERO;
                                for (SalesInfo s : currentSalesInfoList) {
                                    totalSum = safeAdd(totalSum, s.sumReceiptDetail);
                                }

                                BigDecimal remainSum = discountSum;
                                int i = 1;
                                for (SalesInfo s : currentSalesInfoList) {
                                    if (i < currentSalesInfoList.size()) {
                                        BigDecimal extraDiscount = getExtraDiscount(totalSum, discountSum, s.sumReceiptDetail);
                                        s.sumReceiptDetail = safeSubtract(s.sumReceiptDetail, extraDiscount);
                                        s.discountSumReceiptDetail = safeAdd(s.discountSumReceiptDetail, extraDiscount);
                                        remainSum = safeSubtract(remainSum, extraDiscount);
                                        i++;
                                    } else {
                                        s.sumReceiptDetail = safeSubtract(s.sumReceiptDetail, remainSum);
                                        s.discountSumReceiptDetail = safeAdd(s.discountSumReceiptDetail, remainSum);
                                    }
                                }
                            } else {
                                String idCashier = rs.getString("operator"); //operator, id кассира
                                String nameCashier = idCashier != null ? ("Кассир " + idCashier) : null;
                                SalesInfo salesInfo = getSalesInfo(isGiftCard, isReturnGiftCard, nppGroupMachinery, cash_id, numberZReport,
                                        dateReceipt, sqlTimeToLocalTime(timeReceipt), numberReceipt, dateReceipt, sqlTimeToLocalTime(timeReceipt), idCashier,
                                        nameCashier, null, null, null, idBarcode, idItem, null, null, totalQuantity,
                                        price, sum, discountPercent, discountSum, null, discountCard,
                                        null, position, null, idSection, false, null, null, cashRegister);
                                //не слишком красивый хак, распознаём ситуации с продажей и последующей отменой строки
                                //(на самом деле так кассиры узнают цену). "Аннигилируем" эти две строки.
                                List<SalesInfo> saleReturnEntryList = saleReturnMap.get(idBarcode);
                                if (saleReturnEntryList != null) {
                                    boolean found = false;
                                    for (Iterator<SalesInfo> iterator = saleReturnEntryList.iterator(); iterator.hasNext(); ) {
                                        SalesInfo saleReturnEntry = iterator.next();
                                        if (needAnnihilate(saleReturnEntry, totalQuantity, discountSum)) {
                                            iterator.remove();
                                            currentSalesInfoList.remove(saleReturnEntry);
                                            found = true;
                                            break;
                                        }
                                    }
                                    if (!found) {
                                        saleReturnEntryList.add(salesInfo);
                                        currentSalesInfoList.add(salesInfo);
                                    }
                                } else {
                                    saleReturnEntryList = new ArrayList<>();
                                    saleReturnEntryList.add(salesInfo);
                                    currentSalesInfoList.add(salesInfo);
                                }
                                saleReturnMap.put(idBarcode, saleReturnEntryList);
                            }
                            break;
                        case 7: //Оплата
                            currentReadRecordSet.add(id);

                            BigDecimal sumPayment = rs.getBigDecimal(8); //amount, Сумма
                            Integer typePayment = rs.getInt(15); //Payment, Номер оплаты

                            if(customPayments.contains(typePayment)) {
                                payments.add(new Payment(typePayment, sumPayment));
                            } else {
                                if (typePayment == 0)
                                    sumCash = HandlerUtils.safeAdd(sumCash, sumPayment);
                                else if (typePayment == 1)
                                    sumCard = HandlerUtils.safeAdd(sumCard, sumPayment);
                                else if (typePayment == 2) {
                                    sumGiftCard = HandlerUtils.safeAdd(sumGiftCard, sumPayment);
                                } else if (typePayment == 3)
                                    sumCard = HandlerUtils.safeAdd(sumCard, sumPayment);
                                else if(typePayment == 5) {
                                    payments.add(new Payment(salaryPaymentType, sumPayment));
                                } else
                                    sumCash = HandlerUtils.safeAdd(sumCash, sumPayment);
                            }

                            break;
                        case 8: //Закрытие чека
                            currentReadRecordSet.add(id);

                            BigDecimal change = rs.getBigDecimal(17);
                            if (change != null && change.compareTo(BigDecimal.ZERO) != 0) {
                                //отнимаем "сдачу" от подарочного сертификата либо от наличных
                                if (sumGiftCard != null && (sumCash == null || sumCash.compareTo(BigDecimal.ZERO) == 0)) {
                                    change = sumGiftCard.compareTo(BigDecimal.ZERO) < 0 ? safeNegate(change) : change;
                                    sumGiftCard = safeSubtract(sumGiftCard, change);
                                } else {
                                    change = sumCash != null && sumCash.compareTo(BigDecimal.ZERO) < 0 ? safeNegate(change) : change;
                                    sumCash = HandlerUtils.safeSubtract(sumCash, change);
                                }
                            }

                            if(sumCash != null) {
                                payments.add(Payment.getCash(sumCash));
                            }
                            if(sumCard != null) {
                                payments.add(Payment.getCard(sumCard));
                            }

                            Map<String, GiftCard> sumGiftCardMap = new HashMap<>();
                            sumGiftCardMap.put(null, new GiftCard(sumGiftCard));

                            for (SalesInfo salesInfo : currentSalesInfoList) {
                                salesInfo.payments = payments;
                                salesInfo.sumGiftCardMap = sumGiftCardMap;
                            }

                            payments = new ArrayList<>();
                            sumCash = null;
                            sumCard = null;
                            sumGiftCard = null;

                            salesInfoList.addAll(currentSalesInfoList);
                            readRecordSet.addAll(currentReadRecordSet);

                            currentSalesInfoList = new ArrayList<>();
                            currentReadRecordSet = new HashSet<>();
                            break;
                    }
                }
            }
            if (salesInfoList.size() > 0)
                sendSalesLogger.info(logPrefix + String.format("found %s receiptDetails", salesInfoList.size()));
        } catch (SQLException e) {
            sendSalesLogger.error(logPrefix + "failed to read sales. ConnectionString: " + connectionString, e);
            throw Throwables.propagate(e);
        }
        return new EQSSalesBatch(salesInfoList, readRecordSet, directory);
    }

    private boolean needAnnihilate(SalesInfo saleReturnEntry, BigDecimal totalQuantity, BigDecimal discountSum) {
        return saleReturnEntry.quantityReceiptDetail.add(totalQuantity).compareTo(BigDecimal.ZERO) == 0 &&
                (BaseUtils.nullCompareTo(saleReturnEntry.discountSumReceipt, discountSum) == 0);
    }

    private BigDecimal getExtraDiscount(BigDecimal totalSum, BigDecimal discountSum, BigDecimal sumReceiptDetail) {
        if(totalSum != null && discountSum != null && sumReceiptDetail != null) {
            BigDecimal extraDiscount = safeMultiply(discountSum, safeDivide(sumReceiptDetail, totalSum));
            if(extraDiscount != null)
                return safeDivide(BigDecimal.valueOf(safeMultiply(extraDiscount, 100).intValue()), 100);
        }
        return null;
    }

    boolean getBit(int n, int k) {
        return ((n >> k) & 1) == 1;
    }

    @Override
    public void requestSalesInfo(List<RequestExchange> requestExchangeList,
                                 Set<Long> succeededRequests, Map<Long, Throwable> failedRequests, Map<Long, Throwable> ignoredRequests) {
        for (RequestExchange entry : requestExchangeList) {
            Connection conn = null;
            Statement statement = null;
            try {

                for (Map.Entry<String, Set<CashRegisterInfo>> directoryCashRegisterEntry : getDirectoryCashRegisterMap(entry).entrySet()) {
                    EQSConnectionString params = new EQSConnectionString(directoryCashRegisterEntry.getKey());
                    if (params.connectionString != null) {
                        machineryExchangeLogger.info(String.format(logPrefix + "connecting to %s", params.connectionString));
                        conn = DriverManager.getConnection(params.connectionString, params.user, params.password);

                        String dateFrom = entry.dateFrom.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
                        String dateTo = entry.dateTo.plusDays(1).format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
                        machineryExchangeLogger.info(String.format(logPrefix + "RequestSalesInfo: from %s to %s", dateFrom, entry.dateTo));

                        statement = conn.createStatement();
                        String ecr = directoryCashRegisterEntry.getValue().stream().map(cashRegisterInfo -> String.valueOf(cashRegisterInfo.number)).collect(Collectors.joining(","));
                        String query = String.format("UPDATE history SET new = 1 WHERE date >= '%s' AND date <='%s' AND ecr IN (%s)", dateFrom, dateTo, ecr);
                        machineryExchangeLogger.info(logPrefix + "RequestSalesInfo: " + query);
                        statement.execute(query);
                        succeededRequests.add(entry.requestExchange);
                    }
                }
            } catch (Exception e) {
                failedRequests.put(entry.requestExchange, e);
                machineryExchangeLogger.error(logPrefix + "requestSalesInfo failed", e);
            } finally {
                try {
                    if (statement != null)
                        statement.close();
                    if (conn != null)
                        conn.close();
                } catch (SQLException ignored) {
                }
            }
        }
    }

    @Override
    public void finishReadingSalesInfo(EQSSalesBatch salesBatch) {

        for(Map.Entry<String, Set<Integer>> entry : salesBatch.readRecordsMap.entrySet()) {
            String directory = entry.getKey();
            Set<Integer> readRecordSet = entry.getValue();

            EQSConnectionString params = new EQSConnectionString(directory);

            if (params.connectionString != null && readRecordSet != null && !readRecordSet.isEmpty()) {

                Connection conn = null;
                Statement statement = null;

                try {
                    sendSalesLogger.info(String.format(logPrefix + "connecting to %s", params.connectionString));
                    conn = DriverManager.getConnection(params.connectionString, params.user, params.password);
                    conn.setAutoCommit(false);

                    int i = 0;
                    int blockSize = 100000;
                    StringBuilder in = new StringBuilder();
                    for (Integer record : readRecordSet) {
                        if(i >= blockSize) {
                            statement = conn.createStatement();
                            statement.execute(String.format("UPDATE history SET new = 0 WHERE id IN (%s)", in));
                            in = new StringBuilder();
                            i = 0;
                        }
                        in.append(in.length() == 0 ? "" : ",").append(record);
                        i++;
                    }
                    statement = conn.createStatement();
                    statement.execute(String.format("UPDATE history SET new = 0 WHERE id IN (%s)", in));
                    conn.commit();

                } catch (SQLException e) {
                    throw Throwables.propagate(e);
                } finally {
                    try {
                        if (statement != null)
                            statement.close();
                        if (conn != null)
                            conn.close();
                    } catch (SQLException ignored) {
                    }
                }
            }
        }
    }

    @Override
    public void prereadFiles(List<CashRegisterInfo> cashRegisterList) {
        cashRegisterInfoList = new ArrayList<>();
        for (CashRegisterInfo cashRegister : cashRegisterList) {
            if (fitHandler(cashRegister) && cashRegister.directory != null)
                cashRegisterInfoList.add(cashRegister);
        }
    }

    @Override
    public Map<String, SoftCheckInterface.SucceededSoftCheckInfo> requestSucceededSoftCheckInfo() {

        softCheckLogger.info(logPrefix + "requesting succeeded SoftCheckInfo");

        Map<String, SoftCheckInterface.SucceededSoftCheckInfo> result = new HashMap<>();

        EQSSettings eqsSettings = springContext.containsBean("eqsSettings") ? (EQSSettings) springContext.getBean("eqsSettings") : null;
        //механизм включается только явной установкой disableSoftCheck=false (по умолчанию выключен)
        boolean disableSoftCheck = eqsSettings == null || !Boolean.FALSE.equals(eqsSettings.getDisableSoftCheck());
        if (disableSoftCheck) {
            softCheckLogger.info(logPrefix + "softCheck disabled");
            return result;
        }

        Map<Integer, Integer> numberGroupMap = new HashMap<>();
        Set<String> directorySet = new HashSet<>();
        for (CashRegisterInfo cashRegister : cashRegisterInfoList) {
            if (cashRegister.number != null && cashRegister.numberGroup != null)
                numberGroupMap.put(cashRegister.number, cashRegister.numberGroup);
            directorySet.add(cashRegister.directory);
        }

        for (String directory : directorySet) {
            Connection conn = null;
            try {
                EQSConnectionString params = new EQSConnectionString(directory);
                if (params.connectionString == null) {
                    softCheckLogger.error(logPrefix + "No connectionString found for " + directory);
                } else {
                    softCheckLogger.info(String.format(logPrefix + "connecting to %s", params.connectionString));
                    conn = DriverManager.getConnection(params.connectionString, params.user, params.password);

                    try (Statement statement = conn.createStatement()) {
                        //sql_no_cache is workaround of the bug: https://bugs.mysql.com/bug.php?id=31353
                        String query = "SELECT sql_no_cache type, ecr, amount, customer, date, department, store, doc, id " +
                                "FROM history WHERE new = 1 AND type IN (5, 6, 8) ORDER BY ecr, id";
                        ResultSet rs = statement.executeQuery(query);

                        int rows = 0;
                        int closed = 0;
                        int matched = 0;
                        int positionCount = 0;
                        int ignoredPositions = 0;
                        BigDecimal positionAmount = null;

                        while (rs.next()) {
                            rows++;
                            int type = rs.getInt(1);
                            switch (type) {
                                case 5: //Открытие чека
                                    positionCount = 0;
                                    ignoredPositions = 0;
                                    positionAmount = null;
                                    break;
                                case 6: //Регистрация
                                    //учитываем только позиции с department > 0
                                    Integer department = getDepartment(rs.getString(6));
                                    if (department != null && department > 0) {
                                        positionCount++;
                                        positionAmount = rs.getBigDecimal(3);
                                    } else {
                                        ignoredPositions++;
                                    }
                                    break;
                                case 8: //Закрытие чека
                                    closed++;
                                    BigDecimal amount = rs.getBigDecimal(3);
                                    String customer = StringUtils.trimToNull(rs.getString(4));
                                    String reason = softCheckSkipReason(customer, positionCount, positionAmount, amount);
                                    //Обычные продажи выводим только на DEBUG. В customer может быть номер дисконтной карты.
                                    boolean zeroTotal = amount != null && amount.signum() == 0;
                                    if (zeroTotal || softCheckLogger.isDebugEnabled()) {
                                        String details = " store=" + rs.getString("store") + ", ecr=" + rs.getString("ecr")
                                                + ", doc=" + rs.getString("doc") + ", id=" + rs.getString("id")
                                                + ", positionCount=" + positionCount + ", ignoredPositions=" + ignoredPositions
                                                + ", positionAmount=" + positionAmount + ", amount=" + amount;
                                        if (zeroTotal)
                                            softCheckLogger.info(logPrefix + "checking softCheck" + details + (reason == null ? "" : ", skipped: " + reason));
                                        else
                                            softCheckLogger.debug(logPrefix + "checking softCheck" + details + ", skipped: " + reason);
                                    }
                                    if (reason == null) {
                                        matched++;
                                        String invoiceNumber = customer.length() >= 7 ? customer.substring(customer.length() - 7) : customer;
                                        softCheckLogger.info(logPrefix + "found softCheck " + invoiceNumber);
                                        result.put(invoiceNumber, new SoftCheckInterface.SucceededSoftCheckInfo(sqlTimestampToLocalDateTime(rs.getTimestamp(5)), numberGroupMap.get(rs.getInt(2))));
                                    }
                                    break;
                            }
                        }
                        softCheckLogger.info(logPrefix + "softCheck scan completed: rows=" + rows + ", closed=" + closed + ", matched=" + matched);
                    }
                }
            } catch (SQLException e) {
                softCheckLogger.error(logPrefix + "failed to read softCheckInfo. Directory: " + directory, e);
            } finally {
                try {
                    if (conn != null)
                        conn.close();
                } catch (SQLException ignored) {
                }
            }
        }
        return result;
    }

    private static String softCheckSkipReason(String customer, int positionCount, BigDecimal positionAmount, BigDecimal amount) {
        if (customer == null) return "empty customer";
        if (positionCount != 1) return "expected one position with department > 0";
        if (positionAmount == null || positionAmount.signum() != 0) return "expected zero position amount";
        if (amount == null || amount.signum() != 0) return "expected zero closing amount";
        return null;
    }

    private Integer getDepartment(String value) {
        if (value == null)
            return null;
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String appendCheckDigitToBarcode(String barcode, Integer minLength, boolean appendBarcode) {
        if(appendBarcode) {
            if (barcode == null || (minLength != null && barcode.length() < minLength))
                return null;

            try {
                if (barcode.length() == 11) {
                    return appendEAN13("0" + barcode).substring(1, 13);
                } else if (barcode.length() == 12) {
                    return appendEAN13(barcode);
                } else if (barcode.length() == 7) {  //EAN-8
                    int checkSum = 0;
                    for (int i = 0; i <= 6; i = i + 2) {
                        checkSum += Integer.parseInt(String.valueOf(barcode.charAt(i))) * 3;
                        checkSum += i == 6 ? 0 : Integer.parseInt(String.valueOf(barcode.charAt(i + 1)));
                    }
                    checkSum %= 10;
                    if (checkSum != 0)
                        checkSum = 10 - checkSum;
                    return barcode.concat(String.valueOf(checkSum));
                } else
                    return barcode;
            } catch (Exception e) {
                return barcode;
            }
        } else
            return barcode;
    }

    private String removeCheckDigitFromBarcode(String barcode, boolean appendBarcode) {
        if (appendBarcode && barcode != null && (barcode.length() == 13 || barcode.length() == 12 || barcode.length() == 8)) {
            return barcode.substring(0, barcode.length() - 1);
        } else
            return barcode;
    }

    private String appendEAN13(String barcode) {
        int checkSum = 0;
        for (int i = 0; i <= 10; i = i + 2) {
            checkSum += Integer.parseInt(String.valueOf(barcode.charAt(i)));
            checkSum += Integer.parseInt(String.valueOf(barcode.charAt(i + 1))) * 3;
        }
        checkSum %= 10;
        if (checkSum != 0)
            checkSum = 10 - checkSum;
        return barcode.concat(String.valueOf(checkSum));
    }
}
