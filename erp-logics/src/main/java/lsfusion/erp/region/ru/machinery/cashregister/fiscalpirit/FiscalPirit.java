package lsfusion.erp.region.ru.machinery.cashregister.fiscalpirit;

import com.google.common.base.Throwables;
import jssc.SerialPort;
import jssc.SerialPortException;
import org.bouncycastle.util.encoders.Hex;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.*;

import static lsfusion.erp.ERPLoggers.cashRegisterlogger;

public class FiscalPirit {

    private static byte dataDelimiter = 0x1C;

    private static short packetId = 0x27;

    private static Charset charset = Charset.forName("cp866");

    public static SerialPort openPort(String comPort, Integer baudRate, boolean isUnix) {
        try {
            SerialPort serialPort = new SerialPort((isUnix ? "/dev/tty" : "COM") + comPort);
            serialPort.openPort();
            serialPort.setParams(baudRate, 8, 1, 0);
            return serialPort;
        } catch (Exception e) {
            throw new RuntimeException("Open com-port failed: " + e.getMessage(), e);
        }
    }

    public static void closePort(SerialPort serialPort) {
        try {
            if (serialPort != null) {
                serialPort.closePort();
            }
        } catch (SerialPortException e) {
            throw new RuntimeException("Close com-port failed");
        }
    }

    public static void preparePrint(SerialPort serialPort) {
        checkConnection(serialPort);
        if(getStatusFlag(serialPort, 1, 0)) { //1-ый байт, 0-ой бит - Не была вызвана функция “Начало работы”
            startKKT(serialPort);
        }
    }

    public static BigDecimal getCashSum(SerialPort serialPort) {
        PiritReply replySale = checkCountersCommand(serialPort, 3);
        PiritReply replyReturn = checkCountersCommand(serialPort, 5);
        PiritReply replyCashInOut = checkCountersCommand(serialPort, 8);

        BigDecimal saleSum = bytesToBigDecimal(replySale, 1);
        BigDecimal returnSum = bytesToBigDecimal(replyReturn, 1);
        BigDecimal cashInSum = bytesToBigDecimal(replyCashInOut, 3);
        BigDecimal cashOutSum = bytesToBigDecimal(replyCashInOut, 4);

        return safeSubtract(safeAdd(saleSum, cashInSum), safeAdd(returnSum, cashOutSum));
    }

    private static BigDecimal bytesToBigDecimal(PiritReply data, int index) {
        return new BigDecimal(new String((splitData(data.data).get(index))));
    }

    public static Integer printReceipt(SerialPort serialPort, String cashier, ReceiptInstance receipt, List<ReceiptItem> receiptList,
                                       Integer giftCardDepartment, Integer giftCardPaymentType, Integer saleGiftCardPaymentType, boolean sale,
                                       Integer versionPirit, String emailPhone) {
        openZReportIfClosed(serialPort, cashier, versionPirit);
        openDocumentCommand(serialPort, cashier, sale ? "2" : "3");

        for (ReceiptItem item : receiptList) {
            cashRegisterlogger.info("TEMPLOG item: " + trim(item.name, 256) + " / " + item.barcode);
            checkLotCommand(serialPort, item, versionPirit);
            if (versionPirit == 0) {
                setAdditionalPositionDetailsCommand(serialPort, item);
            }
            registerItemCommand(serialPort, item, giftCardDepartment, versionPirit);
        }

        subtotalCommand(serialPort);

        if (receipt.sumDisc != null) {
            discountReceiptCommand(serialPort, receipt.sumDisc);
        }

        if (receipt.sumGiftCard != null) {
            totalCommand(serialPort, receipt.sumGiftCard, giftCardPaymentType != null ? String.valueOf(giftCardPaymentType) : "2");
        }
        if (receipt.sumCard != null) {
            totalCommand(serialPort, receipt.sumCard, "1");
        }
        if (receipt.sumCash != null) {
            totalCommand(serialPort, receipt.sumCash, "0");
        }
        if (receipt.sumPrepayment != null) { //если saleGiftCardPaymentType не задан, считаем наличными
            totalCommand(serialPort, receipt.sumPrepayment, saleGiftCardPaymentType != null ? String.valueOf(saleGiftCardPaymentType) : "0");
        }

        closeDocumentCommand(serialPort, emailPhone);

        return getReceiptNumber(serialPort);
    }

    public static void cancelDocument(SerialPort serialPort) {
        cancelDocumentCommand(serialPort);
    }

    public static void xReport(SerialPort serialPort) {
        xReportCommand(serialPort);
    }

    public static int zReport(SerialPort serialPort, String cashier, Integer versionPirit) {
        openZReportIfClosed(serialPort, cashier, versionPirit);
        zReportCommand(serialPort, cashier);
        return getZReportNumber(serialPort);
    }

    public static void advancePaper(SerialPort serialPort) {
        advancePaperCommand(serialPort);
    }

    public static void inOut(SerialPort serialPort, String cashier, BigDecimal sum, Integer versionPirit) {
        openZReportIfClosed(serialPort, cashier, versionPirit);
        openDocumentCommand(serialPort, cashier, sum.compareTo(BigDecimal.ZERO) > 0 ? "4" : "5");
        inOutDocumentCommand(serialPort, sum.abs());
        closeDocumentCommand(serialPort, "");
    }

    public static void openZReportIfClosed(SerialPort serialPort, String cashier, Integer versionPirit) {
        if (versionPirit == 2) {
            try {
                Object[] flags = VikiPrint.executeCommand(serialPort, 0x00);
                int status = Integer.parseInt((String) flags[1]);
// какой то странный набор команд
//                if ((status & (1L << 2)) != 0) {
//                    VikiPrint.executeCommand(serialPort, 0x21, cashier); // Сформировать отчет о закрытии смены (0x21)
//                } else {
//                    VikiPrint.executeCommand(serialPort, 0x23, cashier); // Открыть смену (0x23)
//                    VikiPrint.executeCommand(serialPort, 0x21, cashier); // Сформировать отчет о закрытии смены (0x21)
//                }
//                VikiPrint.executeCommand(serialPort, 0x23, "Администратор"); // Открыть смену (0x23)
                if ((status & (1L << 2)) == 0) {
                    VikiPrint.executeCommand(serialPort, 0x23, cashier); // Открыть смену (0x23)
                }
            } catch (Exception e) {
                throw Throwables.propagate(e);
            }
        } else {
            if(!getStatusFlag(serialPort, 1, 2)) { // 1-ый байт, 2 бит - открыта ли смена
                openZReportCommand(serialPort, cashier);
            }
        }
    }

    private static boolean getStatusFlag(SerialPort serialPort, int byteIndex, int bitIndex) {
        PiritReply reply = checkStatusFlagsCommand(serialPort);
        List<byte[]> statusFlags = splitData(reply.data);
        Integer flagByte = Integer.parseInt(new String((statusFlags.get(byteIndex))));
        return BigInteger.valueOf(flagByte).testBit(bitIndex);
    }

    private static int getZReportNumber(SerialPort serialPort) {
        PiritReply reply = getReceiptStatusCommand(serialPort);
        String[] receiptNumber = new String(splitData(reply.data).get(2)).split("\\.");
        return Integer.parseInt(receiptNumber[0]);
    }

    private static int getReceiptNumber(SerialPort serialPort) {
        PiritReply reply = getReceiptStatusCommand(serialPort);
        String[] receiptNumber = new String(splitData(reply.data).get(2)).split("\\.");
        return Integer.parseInt(receiptNumber[receiptNumber.length > 1 ? 1 : 0]);
    }

    private static void checkConnection(SerialPort serialPort) {
        byte reply = checkConnectionCommand(serialPort);
        if (reply != 0x06) {
            throw new RuntimeException("No connection");
        }
    }

    private static void startKKT(SerialPort serialPort) {
        LocalDateTime currentDateTime = LocalDateTime.now();
        String date = currentDateTime.toLocalDate().format(DateTimeFormatter.ofPattern("ddMMyy"));
        String time = currentDateTime.toLocalTime().format(DateTimeFormatter.ofPattern("HHmmss"));

        PiritReply reply = startKKTCommand(serialPort, date, time);
        switch (reply.error) {
            case 0x00:
            case 0x0b://todo: время на кассе отличается больше чем на 8 минут, рекомендуется закрыть смену и синхронизировать время
                break;
            case 0x0c:
                throw new RuntimeException("Переданное текущее время меньше времени последней фискальной операции");
            default:
                throw new RuntimeException(reply.getErrorText());
        }
    }

    //---------------------------------------------------------------------------

    private static byte checkConnectionCommand(SerialPort serialPort) {
        return sendBytesToPort(serialPort, new byte[] {(byte) 0x05}, true)[0];
    }

    private static void advancePaperCommand(SerialPort serialPort) {
        sendBytesToPort(serialPort, new byte[] {(byte) 0x0A}, false);
    }

    private static PiritReply checkStatusFlagsCommand(SerialPort serialPort) {
        return sendCommand(serialPort, "00", "Запрос флагов статуса ККТ", true);
    }

    private static PiritReply checkCountersCommand(SerialPort serialPort, int index) {
        return sendCommand(serialPort, "01", "Запрос сменных счетчиков и регистров", joinData(String.valueOf(index)), true);
    }

    private static PiritReply getReceiptStatusCommand(SerialPort serialPort) {
        return sendCommand(serialPort, "03", "Запрос данных по чеку", joinData("2"), true);
    }

    private static PiritReply startKKTCommand(SerialPort serialPort, String date, String time) {
        return sendCommand(serialPort, "10", "Начало работы с ККТ", joinData(date, time), false);
    }

    private static void xReportCommand(SerialPort serialPort) {
        sendCommand(serialPort, "20", "X-отчёт", true);
    }

    private static void zReportCommand(SerialPort serialPort, String cashier) {
        sendCommand(serialPort, "21", "Z-отчёт", joinData(cashier), true);
    }

    private static void openZReportCommand(SerialPort serialPort, String cashier) {
        sendCommand(serialPort, "23", "Открыть смену", joinData(cashier), true);
    }

    private static void openDocumentCommand(SerialPort serialPort, String cashier, String type) {
        sendCommand(serialPort, "30", "Открыть документ", joinData(type, "", cashier, "", "", "", ""), true);
    }

    private static void closeDocumentCommand(SerialPort serialPort, String emailPhone) {
        // emailPhone - Tag1008
        sendCommand(serialPort, "31", "Завершить документ", joinData("", emailPhone, "", "", "", "", "", "", ""), true);
    }

    private static void cancelDocumentCommand(SerialPort serialPort) {
        sendCommand(serialPort, "32", "Аннулировать документ", false);
    }

    private static void setAdditionalPositionDetailsCommand(SerialPort serialPort, ReceiptItem item) {
        if(item.idLot != null && item.tailLot != null) {
            String lot = getLot(item.idLot, item.tailLot);
            sendCommand(serialPort, "24", "Установить дополнительные реквизиты позиции", joinData(lot), true);
        }
    }

    private static void checkLotCommand(SerialPort serialPort, ReceiptItem item, Integer versionPirit) {
        if(item.idLot != null && item.tailLot != null) {
            String lot = getLot(item.idLot, item.tailLot);

            try {

                cashRegisterlogger.info("TEMPLOG lot: " + lot + ", version: " + versionPirit);
                if (versionPirit == 2) {

                    Object[] data = VikiPrint.executeCommand(serialPort, 0x79, 1, lot, 0, 1, 1, 0, 1);
                    int tag2106 = Integer.parseInt((String) data[1]);

                    VikiPrint.executeCommand(serialPort, 0x79, 2, 1);

                    VikiPrint.executeCommand(serialPort, 0x79, 15, lot, 1, 0, tag2106, 0, "");

                } else {

                    sendCommand(serialPort, "79", "Передача КМ в ФН для проверки достоверности КМ", joinData("1", lot, "0", "1", "1", "0", "1"), true);

                    sendCommand(serialPort, "79", "Принятие КМ для включения в документ", joinData("2", "1"), true);

                    sendCommand(serialPort, "79", "Передача КМ для включения в кассовый чек", joinData("15", lot, "1", "0", "0", "0"), true);

                }

            } catch (Exception e) {
                throw Throwables.propagate(e);
            }
        }
    }

    private static String getLot(String idLot, String tailLot) {
        if (tailLot.trim().isEmpty()) {
            // В РФ большинство марок не имеет криптохвостов,
            // поэтому может быть ситуация, что товар не имеет криптохвоста
            return idLot;
        } else {
            return idLot + "$1d" + tailLot.substring(1,7) + "$1d" + tailLot.substring(8);
        }
    }


    private static void registerItemCommand(SerialPort serialPort, ReceiptItem item, Integer giftCardDepartment, Integer versionPirit) {
        String department = giftCardDepartment != null ? String.valueOf(giftCardDepartment) : "0";

        // Параметры: название, код, кол-во, цена, ставка налога, № пп, секция, тип скидки/наценки, код ед.изм, скидка,
        // способ расчета, предмет расчета, страна происхождения - 112 РБ, номер декларации
        // для версии 2 - сумма акциза
        // значение признаков: см. описание в протоколе и manual_pirit2f.pdf

        int valueVAT = item.valueVAT != null ? item.valueVAT.intValue() : 0;
        String numberVAT = valueVAT == 22 ? "10" : valueVAT == 0 ? "3" : "0";

        if (versionPirit == 2) {
            sendCommand(serialPort, "42", "Добавить товарную позицию", joinData(trim(item.name, 256), item.barcode,
                    formatBigDecimal(item.quantity), formatBigDecimal(safeAdd(item.price, safeDivide(item.articleDiscSum, item.quantity))), numberVAT, "0",
                    department, "0", "", formatBigDecimal(safeNegate(item.articleDiscSum)), "4", "1", "112", "0","0"), true);
        } else {
            sendCommand(serialPort, "42", "Добавить товарную позицию", joinData(trim(item.name, 256), item.barcode,
                    formatBigDecimal(item.quantity), formatBigDecimal(safeAdd(item.price, safeDivide(item.articleDiscSum, item.quantity))), numberVAT, "0",
                    department, "0", "", formatBigDecimal(safeNegate(item.articleDiscSum)), "4", "1", "112", "0"), true);
        }
    }

    private static void subtotalCommand(SerialPort serialPort) {
        sendCommand(serialPort, "44", "Подытог", true);
    }

    private static void discountReceiptCommand(SerialPort serialPort, BigDecimal sumDisc) {
        sendCommand(serialPort, "45", "Скидка на чек", joinData("1", "Скидка на чек", formatBigDecimal(sumDisc)), true);
    }

    private static void totalCommand(SerialPort serialPort, BigDecimal sum, String type) {
        sendCommand(serialPort, "47", "Оплата", joinData(type, formatBigDecimal(sum.abs())), true);
    }

    private static void inOutDocumentCommand(SerialPort serialPort, BigDecimal sum) {
        sendCommand(serialPort, "48", "Внесение / изъятие суммы", joinData("", formatBigDecimal(sum)), true);
    }

    //---------------------------------------------------------------------------

    private static PiritReply sendCommand(SerialPort serialPort, String commandID, String commandDescription, boolean throwException) {
        return sendCommand(serialPort, commandID, commandDescription, new byte[]{}, throwException);
    }

    private static PiritReply sendCommand(SerialPort serialPort, String commandID, String commandDescription, byte[] data, boolean throwException) {
        cashRegisterlogger.info(String.format("Command %s (%s), data %s", commandID, commandDescription, Hex.toHexString(data)));
        ByteBuffer command = ByteBuffer.allocate(11 + data.length);
        command.put((byte) 0x02); //stx, 1 byte
        command.put("PIRI".getBytes()); //Пароль связи, 4 bytes

        command.put((byte) packetId++); //ID пакета, 1 byte
        if(packetId > 0xF0) {
            packetId = 0x20;
        }

        assert commandID.length() == 2;
        command.put(commandID.getBytes()); //Код команды, 2 bytes
        command.put(data);
        command.put((byte) 0x03); //etx, 1 byte

        String crc = getCRC(command.array());
        command.put(crc.getBytes()); //crc, 2 bytes
        byte[] reply = sendBytesToPort(serialPort, command.array(), true);
        cashRegisterlogger.info("Reply: " + Hex.toHexString(reply));

        PiritReply result = new PiritReply(Hex.decode(Arrays.copyOfRange(reply, 4, 6))[0], Arrays.copyOfRange(reply, 6, reply.length - 3));
        if (result.error != 0 && throwException) {
            throw new RuntimeException(String.format("Command %s, result: %s", commandID, result.getErrorText()));
        } else {
            return result;
        }

    }

    private static byte[] sendBytesToPort(SerialPort serialPort, byte[] command, boolean hasResponse) {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            final Future<byte[]> future = executor.submit(() -> {
                serialPort.writeBytes(command);
                if(hasResponse) {
                    byte[] result;
                    while ((result = serialPort.readBytes()) == null) {
                        Thread.sleep(100);
                    }
                    return result;
                } else {
                    return null;
                }
            });

            byte[] result;
            try {
                result = future.get(5000, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                throw Throwables.propagate(e);
            }
            return result;
        } catch (InterruptedException | ExecutionException e) {
            throw Throwables.propagate(new RuntimeException("No response (timeout)"));
        } finally {
            executor.shutdownNow();
        }
    }

    private static String getCRC(byte[] bytes) {
        byte result = 0;
        for (int i = 1; i < bytes.length - 2; i++) {
            result = (byte) (result ^ bytes[i]);
        }
        String hex = Integer.toHexString(result >= 0 ? result: (result+256));
        return (hex.length() < 2 ? "0" : "") + hex;
    }

    private static byte[] joinData(String... params) {
        int dataLength = 0;
        for (String a : params) {
            dataLength += a.length();
        }
        ByteBuffer data = ByteBuffer.allocate(dataLength + params.length);
        for (String param : params) {
            data.put(param.getBytes(charset));
            data.put(dataDelimiter);
        }
        return data.array();
    }

    private static List<byte[]> splitData(byte[] array) {
        List<byte[]> byteArrays = new LinkedList<>();
        int begin = 0;
        for (int i = 0; i < array.length; i++) {
            if (array[i] == dataDelimiter) {
                byteArrays.add(Arrays.copyOfRange(array, begin, i));
                begin = i + 1;
            }
        }
        byteArrays.add(Arrays.copyOfRange(array, begin, array.length));
        return byteArrays;
    }

    private static String trim(String input, Integer length) {
        return input == null ? null : (length == null || length >= input.trim().length() ? input.trim() : input.trim().substring(0, length));
    }

    private static String formatBigDecimal(BigDecimal value) {
        return value == null ? "" : String.valueOf(value).replace(",", ".");
    }

    private static BigDecimal safeNegate(BigDecimal operand) {
        return operand == null ? null : operand.negate();
    }

    private static BigDecimal safeAdd(BigDecimal operand1, BigDecimal operand2) {
        if (operand1 == null && operand2 == null)
            return null;
        else return (operand1 == null ? operand2 : (operand2 == null ? operand1 : operand1.add(operand2)));
    }

    private static BigDecimal safeSubtract(BigDecimal operand1, BigDecimal operand2) {
        if (operand1 == null && operand2 == null)
            return null;
        else
            return (operand1 == null ? operand2.negate() : (operand2 == null ? operand1 : operand1.subtract((operand2))));
    }

    private static BigDecimal safeDivide(BigDecimal dividend, BigDecimal quotient) {
        if (dividend == null || quotient == null || quotient.doubleValue() == 0)
            return null;
        return dividend.divide(quotient, 3, RoundingMode.HALF_UP);
    }

    private static class PiritReply {
        byte error;
        byte[] data;

        private PiritReply(byte error, byte[] data) {
            this.error = error;
            this.data = data;
        }

        private String getErrorText() {
            switch (error) {
                case 1:
                    return "Не была вызвана функция 'Начало работы'";
                case 3:
                    return "Некорректный формат или параметр команды";
                case 10:
                    return "24 часа смены истекли";
                default:
                    return "Неизвестная ошибка " + error;
            }
        }

    }
}