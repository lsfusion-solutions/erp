package equ.srv;

import com.google.common.base.Throwables;
import equ.api.MachineryInfo;
import equ.api.cashregister.CashRegisterInfo;
import equ.api.scales.ScalesInfo;
import equ.api.stoplist.StopListInfo;
import equ.api.stoplist.StopListItem;
import lsfusion.base.col.MapFact;
import lsfusion.base.col.interfaces.immutable.ImMap;
import lsfusion.base.col.interfaces.immutable.ImOrderMap;
import lsfusion.base.col.interfaces.immutable.ImRevMap;
import lsfusion.interop.form.property.Compare;
import lsfusion.server.data.expr.Expr;
import lsfusion.server.data.expr.key.KeyExpr;
import lsfusion.server.data.query.build.QueryBuilder;
import lsfusion.server.data.sql.exception.SQLHandledException;
import lsfusion.server.data.value.DataObject;
import lsfusion.server.data.value.ObjectValue;
import lsfusion.server.language.ScriptingErrorLog;
import lsfusion.server.language.ScriptingLogicsModule;
import lsfusion.server.language.action.LA;
import lsfusion.server.language.property.LP;
import lsfusion.server.logics.BusinessLogics;
import lsfusion.server.logics.action.controller.stack.ExecutionStack;
import lsfusion.server.logics.action.session.DataSession;
import lsfusion.server.logics.classes.ConcreteClass;
import lsfusion.server.logics.classes.data.StringClass;
import lsfusion.server.logics.classes.user.ConcreteCustomClass;
import lsfusion.server.logics.classes.user.CustomClass;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;

import static org.apache.commons.lang3.StringUtils.trim;
import static org.apache.commons.lang3.StringUtils.trimToEmpty;

public class StopListEquipmentServer {
    static ScriptingLogicsModule cashRegisterLM;
    static ScriptingLogicsModule equipmentLM;
    static ScriptingLogicsModule equipmentStopListLM;
    static ScriptingLogicsModule machineryLM;
    static ScriptingLogicsModule scalesLM;
    static ScriptingLogicsModule scalesItemLM;
    static ScriptingLogicsModule stopListLM;

    public static void init(BusinessLogics BL) {
        cashRegisterLM = BL.getModule("EquipmentCashRegister");
        equipmentLM = BL.getModule("Equipment");
        equipmentStopListLM = BL.getModule("EquipmentStopList");
        machineryLM = BL.getModule("Machinery");
        scalesLM = BL.getModule("EquipmentScales");
        scalesItemLM = BL.getModule("ScalesItem");
        stopListLM = BL.getModule("StopList");
    }

    public static boolean enabledStopListInfo() {
        return (cashRegisterLM != null || scalesLM != null)  && stopListLM != null;
    }

    public static List<StopListInfo> readStopListInfo(BusinessLogics BL, ExecutionStack stack, EquipmentServer server, String sidEquipmentServer) throws SQLException {

        List<StopListInfo> stopListInfoList = new ArrayList<>();
        Map<String, StopListInfo> stopListInfoMap = new HashMap<>();
        if(machineryLM != null && stopListLM != null) {
            Set<String> incompleteStopLists = Collections.emptySet();
            try (DataSession session = server.createSession()) {
                ObjectValue equipmentServerObject = null;
                if (equipmentStopListLM != null) {
                    if (sidEquipmentServer == null)
                        return stopListInfoList;
                    equipmentServerObject = equipmentLM.findProperty("sidTo[STRING[20]]").readClasses(session, new DataObject(sidEquipmentServer));
                    if (!(equipmentServerObject instanceof DataObject))
                        return stopListInfoList;
                }

                KeyExpr stopListExpr = new KeyExpr("stopList");
                ImRevMap<Object, KeyExpr> slKeys = MapFact.singletonRev("stopList", stopListExpr);
                QueryBuilder<Object, Object> slQuery = new QueryBuilder<>(slKeys);
                String[] slNames = new String[]{"excludeStopList", "numberStopList", "fromDateStopList", "fromTimeStopList",
                        "toDateStopList", "toTimeStopList"};
                LP<?>[] slProperties = stopListLM.findProperties("exclude[StopList]", "number[StopList]", "fromDate[StopList]", "fromTime[StopList]",
                        "toDate[StopList]", "toTime[StopList]");
                for (int i = 0; i < slProperties.length; i++) {
                    slQuery.addProperty(slNames[i], slProperties[i].getExpr(stopListExpr));
                }
                if (equipmentStopListLM != null) {
                    slQuery.and(equipmentStopListLM.findProperty("needToLoadCandidate[StopList,EquipmentServer]").getExpr(stopListExpr, equipmentServerObject.getExpr()).getWhere());
                } else {
                    slQuery.and(stopListLM.findProperty("number[StopList]").getExpr(stopListExpr).getWhere());
                    slQuery.and(stopListLM.findProperty("isPosted[StopList]").getExpr(stopListExpr).getWhere());
                    slQuery.and(stopListLM.findProperty("toExportMachinery[StopList]").getExpr(stopListExpr).getWhere());
                }
                ImOrderMap<ImMap<Object, DataObject>, ImMap<Object, ObjectValue>> slResult = slQuery.executeClasses(session,
                        MapFact.singletonOrder((Object) "numberStopList", false));

                for (int i = 0, size = slResult.size(); i < size; i++) {
                    Map<String, Map<String, Set<MachineryInfo>>> stockMap = null;
                    DataObject stopListObject = slResult.getKey(i).get("stopList");
                    ImMap<Object, ObjectValue> slEntry = slResult.getValue(i);
                    String numberStopList = trim((String) slEntry.get("numberStopList").getValue());
                    boolean excludeStopList = slEntry.get("excludeStopList").getValue() != null;
                    LocalDate dateFrom = (LocalDate) slEntry.get("fromDateStopList").getValue();
                    LocalDate dateTo = (LocalDate) slEntry.get("toDateStopList").getValue();
                    LocalTime timeFrom = (LocalTime) slEntry.get("fromTimeStopList").getValue();
                    LocalTime timeTo = (LocalTime) slEntry.get("toTimeStopList").getValue();

                    Set<String> idStockSet = new HashSet<>();
                    Map<String, Set<MachineryInfo>> handlerMachineryMap = new HashMap<>();
                    Map<Integer, Set<String>> itemsInGroupMachineryMap = new HashMap();
                    KeyExpr stockExpr = new KeyExpr("stock");
                    KeyExpr groupMachineryExpr = new KeyExpr("groupMachinery");
                    ImRevMap<Object, KeyExpr> stockKeys = MapFact.toRevMap("stock", stockExpr, "groupMachinery", groupMachineryExpr);
                    QueryBuilder<Object, Object> stockQuery = new QueryBuilder<>(stockKeys);
                    stockQuery.addProperty("idStock", stopListLM.findProperty("id[Stock]").getExpr(stockExpr));
                    stockQuery.addProperty("nppGroupMachinery", machineryLM.findProperty("npp[GroupMachinery]").getExpr(groupMachineryExpr));
                    stockQuery.and(stopListLM.findProperty("in[Stock,StopList]").getExpr(stockExpr, stopListObject.getExpr()).getWhere());
                    stockQuery.and(stopListLM.findProperty("overIn[GroupMachinery,StopList]").getExpr(groupMachineryExpr, stopListObject.getExpr()).getWhere());
                    stockQuery.and(machineryLM.findProperty("stock[GroupMachinery]").getExpr(groupMachineryExpr).compare(stockExpr, Compare.EQUALS));
                    if (equipmentStopListLM != null) {
                        stockQuery.and(equipmentStopListLM.findProperty("stopListServer[GroupMachinery]").getExpr(groupMachineryExpr).compare(equipmentServerObject.getExpr(), Compare.EQUALS));
                        stockQuery.and(stopListLM.findProperty("succeeded[Stock,StopList]").getExpr(stockExpr, stopListObject.getExpr()).getWhere().not());
                        stockQuery.and(equipmentStopListLM.findProperty("succeeded[Stock,StopList,EquipmentServer]").getExpr(stockExpr, stopListObject.getExpr(), equipmentServerObject.getExpr()).getWhere().not());
                    } else {
                        stockQuery.and(stopListLM.findProperty("id[Stock]").getExpr(stockExpr).getWhere());
                        stockQuery.and(stopListLM.findProperty("notSucceeded[Stock,StopList]").getExpr(stockExpr, stopListObject.getExpr()).getWhere());
                        stockQuery.and(equipmentLM.findProperty("equipmentServer[GroupMachinery]").getExpr(groupMachineryExpr).getWhere());
                        stockQuery.and(machineryLM.findProperty("active[GroupMachinery]").getExpr(groupMachineryExpr).getWhere());
                    }
                    ImOrderMap<ImMap<Object, DataObject>, ImMap<Object, ObjectValue>> stockResult = stockQuery.executeClasses(session);
                    for (int j = 0; j < stockResult.size(); j++) {
                        ImMap<Object, ObjectValue> stockEntry = stockResult.getValue(j);
                        String idStock = trim((String) stockEntry.get("idStock").getValue());
                        idStockSet.add(idStock);
                        if(stockMap == null)
                            stockMap = getStockMap(session, stopListObject, equipmentServerObject);
                        if(stockMap.containsKey(idStock))
                            for (Map.Entry<String, Set<MachineryInfo>> entry : stockMap.get(idStock).entrySet()) {
                                handlerMachineryMap.computeIfAbsent(entry.getKey(), k -> new HashSet<>()).addAll(entry.getValue());
                            }
                        Integer groupMachinery = (Integer) stockEntry.get("nppGroupMachinery").getValue();
                        Set<String> itemsInGroupMachinerySet = new HashSet<>();
                        if(!itemsInGroupMachineryMap.containsKey(groupMachinery)) {
                            itemsInGroupMachinerySet.addAll(getInGroupMachineryItemSet(session, stopListObject, stockResult.getKey(j).get("groupMachinery")));
                            itemsInGroupMachineryMap.put(groupMachinery, itemsInGroupMachinerySet);
                        }
                    }

                    if (!handlerMachineryMap.isEmpty()) {
                        Map<String, StopListItem> stopListItemMap = getStopListItemMap(session, stopListObject, idStockSet);
                        StopListInfo stopList = stopListInfoMap.get(numberStopList);
                        Map<Integer, Set<String>> inGroupMachineryItemMap = stopList == null ? new HashMap<>() : stopList.inGroupMachineryItemMap;
                        inGroupMachineryItemMap.putAll(itemsInGroupMachineryMap);
                        stopListInfoMap.put(numberStopList, new StopListInfo(excludeStopList, numberStopList,
                                dateFrom, timeFrom, dateTo, timeTo, idStockSet, inGroupMachineryItemMap, stopListItemMap, handlerMachineryMap));
                    }
                }

                stopListInfoList.addAll(stopListInfoMap.values());
                if (equipmentStopListLM != null) {
                    incompleteStopLists = getIncompleteStopLists(session, equipmentServerObject);
                }
            } catch (ScriptingErrorLog.SemanticErrorException | SQLHandledException e) {
                throw Throwables.propagate(e);
            }
            if (!incompleteStopLists.isEmpty()) {
                try (DataSession session = server.createSession()) {
                    LA<?> completeAction = equipmentStopListLM.findAction("succeedStopListIfComplete[STRING]");
                    for (String numberStopList : incompleteStopLists) {
                        completeAction.execute(session, stack, new DataObject(numberStopList));
                    }
                    session.applyException(BL, stack);
                } catch (Exception e) {
                    EquipmentLoggers.equipmentLogger.error("Failed to complete stop-lists " + incompleteStopLists, e);
                }
            }
        }

        return stopListInfoList;
    }

    private static Set<String> getIncompleteStopLists(DataSession session, ObjectValue equipmentServerObject) throws ScriptingErrorLog.SemanticErrorException, SQLException, SQLHandledException {
        Set<String> numbers = new HashSet<>();
        KeyExpr stockExpr = new KeyExpr("stock");
        KeyExpr stopListExpr = new KeyExpr("stopList");
        ImRevMap<Object, KeyExpr> keys = MapFact.toRevMap("stock", stockExpr, "stopList", stopListExpr);
        QueryBuilder<Object, Object> query = new QueryBuilder<>(keys);
        query.addProperty("numberStopList", stopListLM.findProperty("number[StopList]").getExpr(stopListExpr));
        query.and(equipmentStopListLM.findProperty("succeeded[Stock,StopList,EquipmentServer]").getExpr(stockExpr, stopListExpr, equipmentServerObject.getExpr()).getWhere());
        query.and(stopListLM.findProperty("in[Stock,StopList]").getExpr(stockExpr, stopListExpr).getWhere());
        query.and(stopListLM.findProperty("succeeded[Stock,StopList]").getExpr(stockExpr, stopListExpr).getWhere().not());
        query.and(stopListLM.findProperty("isPosted[StopList]").getExpr(stopListExpr).getWhere());
        query.and(stopListLM.findProperty("toExport[StopList]").getExpr(stopListExpr).getWhere());
        query.and(equipmentStopListLM.findProperty("serversSucceeded[Stock,StopList]").getExpr(stockExpr, stopListExpr).getWhere());
        ImOrderMap<ImMap<Object, Object>, ImMap<Object, Object>> result = query.execute(session);
        for (int i = 0, size = result.size(); i < size; i++) {
            String number = trim((String) result.getValue(i).get("numberStopList"));
            if (number != null)
                numbers.add(number);
        }
        return numbers;
    }

    private static Map<String, Map<String, Set<MachineryInfo>>> getStockMap(DataSession session, DataObject stopListObject, ObjectValue equipmentServerObject) throws ScriptingErrorLog.SemanticErrorException, SQLException, SQLHandledException {
        Map<String, Map<String, Set<MachineryInfo>>> stockMap = new HashMap<>();

        KeyExpr groupMachineryExpr = new KeyExpr("groupMachinery");
        KeyExpr machineryExpr = new KeyExpr("machinery");
        ImRevMap<Object, KeyExpr> machineryKeys = MapFact.toRevMap("groupMachinery", groupMachineryExpr, "machinery", machineryExpr);
        QueryBuilder<Object, Object> machineryQuery = new QueryBuilder<>(machineryKeys);

        String[] groupMachineryNames = new String[] {"nppGroupMachinery", "handlerModelGroupMachinery", "idStockGroupMachinery"};
        LP[] groupMachineryProperties = machineryLM.findProperties("npp[GroupMachinery]", "handlerModel[GroupMachinery]", "idStock[GroupMachinery]");
        for (int i = 0; i < groupMachineryProperties.length; i++) {
            machineryQuery.addProperty(groupMachineryNames[i], groupMachineryProperties[i].getExpr(groupMachineryExpr));
        }
        machineryQuery.addProperty("overDirectoryMachinery", machineryLM.findProperty("overDirectory[Machinery]").getExpr(machineryExpr));
        machineryQuery.addProperty("portMachinery", machineryLM.findProperty("port[Machinery]").getExpr(machineryExpr));
        machineryQuery.addProperty("nppMachinery", machineryLM.findProperty("npp[Machinery]").getExpr(machineryExpr));
        if(cashRegisterLM != null) {
            machineryQuery.addProperty("overDepartmentNumber", cashRegisterLM.findProperty("overDepartmentNumber[Machinery]").getExpr(machineryExpr));
            machineryQuery.addProperty("useValueIdUOM", cashRegisterLM.findProperty("useValueIdUOM[CashRegister]").getExpr(machineryExpr));
        }

        machineryQuery.and(machineryLM.findProperty("groupMachinery[Machinery]").getExpr(machineryExpr).compare(groupMachineryExpr, Compare.EQUALS));
        machineryQuery.and(stopListLM.findProperty("overIn[GroupMachinery,StopList]").getExpr(groupMachineryExpr, stopListObject.getExpr()).getWhere());
        if (equipmentStopListLM != null) {
            Expr stockExpr = machineryLM.findProperty("stock[GroupMachinery]").getExpr(groupMachineryExpr);
            machineryQuery.and(equipmentStopListLM.findProperty("stopListServer[GroupMachinery]").getExpr(groupMachineryExpr).compare(equipmentServerObject.getExpr(), Compare.EQUALS));
            machineryQuery.and(equipmentStopListLM.findProperty("inStopList[Machinery]").getExpr(machineryExpr).getWhere());
            machineryQuery.and(stopListLM.findProperty("succeeded[Stock,StopList]").getExpr(stockExpr, stopListObject.getExpr()).getWhere().not());
            machineryQuery.and(equipmentStopListLM.findProperty("succeeded[Stock,StopList,EquipmentServer]").getExpr(stockExpr, stopListObject.getExpr(), equipmentServerObject.getExpr()).getWhere().not());
        } else {
            machineryQuery.and(machineryLM.findProperty("handlerModel[GroupMachinery]").getExpr(groupMachineryExpr).getWhere());
            machineryQuery.and(machineryLM.findProperty("idStock[GroupMachinery]").getExpr(groupMachineryExpr).getWhere());
            machineryQuery.and(machineryLM.findProperty("active[GroupMachinery]").getExpr(groupMachineryExpr).getWhere());
            machineryQuery.and(equipmentLM.findProperty("equipmentServer[GroupMachinery]").getExpr(groupMachineryExpr).getWhere());
        }
        ImOrderMap<ImMap<Object, DataObject>, ImMap<Object, ObjectValue>> machineryResult = machineryQuery.executeClasses(session);
        CustomClass cashRegisterClass = cashRegisterLM == null ? null : (CustomClass) cashRegisterLM.findClass("CashRegister");
        CustomClass scalesClass = scalesLM == null ? null : (CustomClass) scalesLM.findClass("Scales");
        for (int i = 0; i < machineryResult.size(); i++) {
            ImMap<Object, ObjectValue> values = machineryResult.getValue(i);
            Integer nppGroupMachinery = (Integer) values.get("nppGroupMachinery").getValue();
            String handlerModel = (String) values.get("handlerModelGroupMachinery").getValue();
            String directory = trim((String) values.get("overDirectoryMachinery").getValue());
            String port = trim((String) values.get("portMachinery").getValue());
            Integer nppMachinery = (Integer) values.get("nppMachinery").getValue();
            ConcreteClass machineryClass = machineryResult.getKey(i).get("machinery").objectClass;
            boolean isCashRegister = cashRegisterClass != null && machineryClass instanceof CustomClass && ((CustomClass) machineryClass).isChild(cashRegisterClass);
            boolean isScales = scalesClass != null && machineryClass instanceof CustomClass && ((CustomClass) machineryClass).isChild(scalesClass);
            //only cash registers and scales receive stop lists, the rest must not enter the distribution
            if(!isCashRegister && !isScales)
                continue;
            String idStockGroupMachinery = trim((String) values.get("idStockGroupMachinery").getValue());

            Map<String, Set<MachineryInfo>> handlerMap = stockMap.containsKey(idStockGroupMachinery) ? stockMap.get(idStockGroupMachinery) : new HashMap<>();
            if(!handlerMap.containsKey(handlerModel))
                handlerMap.put(handlerModel, new HashSet<>());
            if(isCashRegister) {
                Integer overDepartNumber = (Integer) values.get("overDepartmentNumber").getValue();
                boolean useValueIdUOM = values.get("useValueIdUOM").getValue() != null;
                handlerMap.get(handlerModel).add(new CashRegisterInfo(nppGroupMachinery, nppMachinery, handlerModel, port,
                        directory, idStockGroupMachinery, overDepartNumber, useValueIdUOM));
            } else if(isScales){
                handlerMap.get(handlerModel).add(new ScalesInfo(nppGroupMachinery, nppMachinery, handlerModel, port, directory, idStockGroupMachinery));
            }
            stockMap.put(idStockGroupMachinery, handlerMap);
        }
        return stockMap;
    }

    private static Map<String, StopListItem> getStopListItemMap(DataSession session, DataObject stopListObject, Set<String> idStockSet) throws ScriptingErrorLog.SemanticErrorException, SQLException, SQLHandledException {
        Map<String, StopListItem> stopListItemList = new HashMap<>();

        KeyExpr sldExpr = new KeyExpr("stopListDetail");
        ImRevMap<Object, KeyExpr> sldKeys = MapFact.singletonRev("stopListDetail", sldExpr);
        QueryBuilder<Object, Object> sldQuery = new QueryBuilder<>(sldKeys);
        String[] sldNames = new String[] {"idBarcodeSkuStopListDetail", "idSkuStopListDetail", "nameSkuStopListDetail", "idSkuGroupStopListDetail",
                "nameSkuGroupStopListDetail", "idUOM", "innerIdUOM", "shortNameUOMSkuStopListDetail", "infoStopListDetail",
                "splitSkuStopListDetail", "passScalesSkuStopListDetail", "flagsSkuStopListDetail", "valueVATSkuStopListDetail", "priceStopListDetail",
                "barcodes"};
        LP[] sldProperties = stopListLM.findProperties("idBarcodeSku[StopListDetail]", "overIdSku[StopListDetail]", "nameSku[StopListDetail]", "idSkuGroup[StopListDetail]",
                "nameSkuGroup[StopListDetail]", "idUOM[StopListDetail]", "innerIdUOM[StopListDetail]", "shortNameUOMSku[StopListDetail]", "info[StopListDetail]",
                "splitSku[StopListDetail]", "passScalesSku[StopListDetail]", "flagsSku[StopListDetail]", "valueVATSku[StopListDetail]", "price[StopListDetail]",
                "barcodes[StopListDetail]");
        for (int i = 0; i < sldProperties.length; i++) {
            sldQuery.addProperty(sldNames[i], sldProperties[i].getExpr(sldExpr));
        }
        //the PLU numbers of all the stocks are read in the same query instead of a query for each detail and stock
        List<String> pluStockList = new ArrayList<>(idStockSet);
        if(scalesItemLM != null) {
            LP<?> skuStopListDetail = stopListLM.findProperty("sku[StopListDetail]");
            LP<?> pluIdStockSku = scalesItemLM.findProperty("pluIdStockSku[STRING[100],Item]");
            for (int i = 0; i < pluStockList.size(); i++) {
                sldQuery.addProperty("pluNumber" + i, pluIdStockSku.getExpr(new DataObject(pluStockList.get(i)).getExpr(), skuStopListDetail.getExpr(sldExpr)));
            }
            sldQuery.and(skuStopListDetail.getExpr(sldExpr).getWhere());
        }
        sldQuery.and(stopListLM.findProperty("idBarcodeSku[StopListDetail]").getExpr(sldExpr).getWhere());
        sldQuery.and(stopListLM.findProperty("stopList[StopListDetail]").getExpr(sldExpr).compare(stopListObject, Compare.EQUALS));
        sldQuery.and(stopListLM.findProperty("skip[StopListDetail]").getExpr(sldExpr).getWhere().not());
        ImOrderMap<ImMap<Object, DataObject>, ImMap<Object, ObjectValue>> sldResult = sldQuery.executeClasses(session);
        for (int i = 0; i < sldResult.size(); i++) {
            ImMap<Object, ObjectValue> values = sldResult.getValue(i);
            String idBarcode = trim((String) values.get("idBarcodeSkuStopListDetail").getValue());
            String idItem = trim((String) values.get("idSkuStopListDetail").getValue());
            String nameItem = trim((String) values.get("nameSkuStopListDetail").getValue());
            String idSkuGroup = trim((String) values.get("idSkuGroupStopListDetail").getValue());
            String nameSkuGroup = trim((String) values.get("nameSkuGroupStopListDetail").getValue());
            String idUOM = trim((String) values.get("idUOM").getValue());
            Integer innerIdUOM = (Integer) values.get("innerIdUOM").getValue();
            String shortNameUOM = trim((String) values.get("shortNameUOMSkuStopListDetail").getValue());
            String info = trim((String) values.get("infoStopListDetail").getValue());
            boolean split = values.get("splitSkuStopListDetail").getValue() != null;
            boolean passScales = values.get("passScalesSkuStopListDetail").getValue() != null;
            Integer flags = (Integer) values.get("flagsSkuStopListDetail").getValue();
            BigDecimal valueVAT = (BigDecimal) values.get("valueVATSkuStopListDetail").getValue();
            BigDecimal price = (BigDecimal) values.get("priceStopListDetail").getValue();
            List<Long> barcodeObjectList = getBarcodeObjectList(trimToEmpty((String) values.get("barcodes").getValue()));
            Map<String, Integer> stockPluNumberMap = new HashMap<>();
            for (int j = 0; j < pluStockList.size(); j++) {
                //without the ScalesItem module there are no PLU numbers
                stockPluNumberMap.put(pluStockList.get(j), scalesItemLM != null ? (Integer) values.get("pluNumber" + j).getValue() : null);
            }
            stopListItemList.put(idBarcode, new StopListItem(stockPluNumberMap, idItem, idBarcode, nameItem, price, split,
                    null, null, null, passScales, valueVAT, null, flags, idSkuGroup,
                    nameSkuGroup, idUOM, shortNameUOM, info, null, barcodeObjectList, innerIdUOM));
        }
        return stopListItemList;
    }

    private static List<Long> getBarcodeObjectList(String barcodes) {
        List<Long> result = new ArrayList<>();
        for (String barcode : barcodes.split(",")) {
            result.add(Long.parseLong(barcode));
        }
        return result;
    }

    private static Set<String> getInGroupMachineryItemSet(DataSession session, DataObject stopListObject, DataObject groupMachineryObject) throws ScriptingErrorLog.SemanticErrorException, SQLException, SQLHandledException {
        Set<String> inGroupMachineryItemSet = new HashSet<>();

        KeyExpr sldExpr = new KeyExpr("stopListDetail");
        ImRevMap<Object, KeyExpr> keys = MapFact.singletonRev("stopListDetail", sldExpr);
        QueryBuilder<Object, Object> query = new QueryBuilder<>(keys);
        query.addProperty("idSkuStopListDetail", stopListLM.findProperty("idSku[StopListDetail]").getExpr(sldExpr));
        query.and(stopListLM.findProperty("in[GroupMachinery,StopListDetail]").getExpr(groupMachineryObject.getExpr(), sldExpr).getWhere());
        query.and(stopListLM.findProperty("stopList[StopListDetail]").getExpr(sldExpr).compare(stopListObject, Compare.EQUALS));
        ImOrderMap<ImMap<Object, Object>, ImMap<Object, Object>> result = query.execute(session);
        for (int i = 0; i < result.size(); i++) {
            String idItem = trim((String) result.getValue(i).get("idSkuStopListDetail"));
            inGroupMachineryItemSet.add(idItem);
        }
        return inGroupMachineryItemSet;
    }



    public static void errorStopListReport(BusinessLogics BL, ExecutionStack stack, EquipmentServer server, String numberStopList, Exception e) {
        if(stopListLM != null) {
            try (DataSession session = server.createSession()) {
                DataObject errorObject = session.addObject((ConcreteCustomClass) stopListLM.findClass("StopListError"));
                ObjectValue stopListObject = stopListLM.findProperty("stopList[BPSTRING[18]]").readClasses(session, new DataObject(numberStopList));
                stopListLM.findProperty("stopList[StopListError]").change(stopListObject, session, errorObject);
                stopListLM.findProperty("data[StopListError]").change(e.toString(), session, errorObject);
                stopListLM.findProperty("date[StopListError]").change(LocalDateTime.now(), session, errorObject);
                OutputStream os = new ByteArrayOutputStream();
                e.printStackTrace(new PrintStream(os));
                stopListLM.findProperty("errorTrace[StopListError]").change(os.toString(), session, errorObject);

                session.applyException(BL, stack);
            } catch (Exception e2) {
                throw Throwables.propagate(e2);
            }
        }
    }

    public static void succeedStopList(BusinessLogics BL, ExecutionStack stack, EquipmentServer server, String numberStopList, Set<String> idStockSet, String sidEquipmentServer) {
        if (stopListLM != null && !idStockSet.isEmpty()) {
            if (equipmentStopListLM != null) {
                try (DataSession session = server.createSession()) {
                    LP<?> succeededStock = equipmentStopListLM.findProperty("succeededStock[STRING]");
                    for (String idStock : idStockSet) {
                        if (idStock != null)
                            succeededStock.change(true, session, new DataObject(idStock, StringClass.instance));
                    }
                    equipmentStopListLM.findAction("succeedStopListServer[STRING,STRING]")
                            .execute(session, stack, new DataObject(numberStopList), new DataObject(sidEquipmentServer));
                    session.applyException(BL, stack);
                } catch (Exception e) {
                    throw Throwables.propagate(e);
                }
                //parallel servers don't see each other's uncommitted marks, so completeness of this stop-list is rechecked in a new session
                try (DataSession session = server.createSession()) {
                    equipmentStopListLM.findAction("succeedStopListIfComplete[STRING]")
                            .execute(session, stack, new DataObject(numberStopList));
                    session.applyException(BL, stack);
                } catch (Exception e) {
                    EquipmentLoggers.equipmentLogger.error("Failed to complete stop-list " + numberStopList, e);
                }
            } else {
                try (DataSession session = server.createSession()) {
                    LA<?> succeedStopListAction = stopListLM.findAction("succeedStopList[STRING,STRING]");
                    for (String idStock : idStockSet) {
                        succeedStopListAction.execute(session, stack, new DataObject(numberStopList), new DataObject(idStock));
                    }
                    session.applyException(BL, stack);
                } catch (Exception e) {
                    throw Throwables.propagate(e);
                }
            }
        }
    }

}
