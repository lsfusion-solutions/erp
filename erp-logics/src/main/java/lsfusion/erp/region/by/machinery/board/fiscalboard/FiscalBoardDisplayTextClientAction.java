package lsfusion.erp.region.by.machinery.board.fiscalboard;

import jssc.SerialPort;
import jssc.SerialPortException;
import lsfusion.interop.action.ClientAction;
import lsfusion.interop.action.ClientActionDispatcher;
import purejavacomm.*;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.concurrent.atomic.AtomicLong;

import static lsfusion.erp.ERPLoggers.cashRegisterlogger;


public class FiscalBoardDisplayTextClientAction implements ClientAction {

    // записи на табло идут из основного потока (строка чека, итоги) и из фоновых (отложенный сброс текста):
    // по одной, иначе вторая натыкается на занятый порт
    private static final Object portLock = new Object();
    // номер последней записи: отложенный сброс не выводится, если после его назначения на табло уже писали
    private static final AtomicLong lastWrite = new AtomicLong();

    String line1;
    String line2;
    Integer baudRateBoard;
    Integer comPortBoard;
    String comLibrary;
    Integer timeout;

    public FiscalBoardDisplayTextClientAction(String line1, String line2, Integer baudRateBoard, Integer comPortBoard, boolean uppercase, String comLibrary, Integer timeout) {
        this.line1 = uppercase(line1, uppercase);
        this.line2 = uppercase(line2, uppercase);
        this.baudRateBoard = baudRateBoard;
        this.comPortBoard = comPortBoard;
        this.comLibrary = comLibrary;
        this.timeout = timeout;
    }


    public Object dispatch(ClientActionDispatcher dispatcher) {

        if (baudRateBoard != null && comPortBoard != null) {

            if (timeout != null) {
                long write = lastWrite.incrementAndGet();
                new Thread(() -> {
                    try {
                        Thread.sleep(timeout);
                        synchronized (portLock) {
                            if (lastWrite.get() == write)
                                writeToPort();
                            else
                                cashRegisterlogger.info("Board writeToPort skipped: newer text already sent");
                        }
                    } catch (InterruptedException ignored) {
                    } catch (Throwable t) {
                        // фоновая запись: кассиру не показываем, только в лог
                        cashRegisterlogger.error("Board writeToPort failed in background", t);
                    }

                }).start();
            } else {
                lastWrite.incrementAndGet();
                synchronized (portLock) {
                    return writeToPort();
                }
            }
        }
        return null;
    }

    private String uppercase(String line, boolean uppercase) {
        return uppercase ? line.toUpperCase() : line;
    }

    private boolean writeToPort() {
        long time = System.currentTimeMillis();
        try {
            String comPort = "COM" + comPortBoard;
            cashRegisterlogger.info(String.format("Board writeToPort started: %s, %s", comPort, comLibrary));
            byte[] line1Bytes = line1.getBytes(Charset.forName("cp866"));
            byte[] line2Bytes = line2.getBytes(Charset.forName("cp866"));
            logStep("getBytes", time);
            boolean useJssc = comLibrary != null && comLibrary.equals("ScannerDaemon_ComLibrary.jssc");
            if (useJssc) {
                writeJssc(comPort, baudRateBoard, line1Bytes, line2Bytes);
            } else {
                boolean usePureJavaComm = comLibrary != null && comLibrary.equals("ScannerDaemon_ComLibrary.pureJavaComm");
                if (usePureJavaComm) {
                    writePureJavaComm(comPort, baudRateBoard, line1Bytes, line2Bytes);
                } else {
                    writeJSerialComm(comPort, baudRateBoard, line1Bytes, line2Bytes);
                }
            }


        } catch (SerialPortException | UnsupportedCommOperationException | IOException | PortInUseException |
                 NoSuchPortException e) {
            cashRegisterlogger.info(String.format("Board writeToPort failed: %s ms", (System.currentTimeMillis() - time)), e);
            return false;
        }
        cashRegisterlogger.info(String.format("Board writeToPort finished: %s ms", (System.currentTimeMillis() - time)));
        return true;
    }

    // a line after each step, so that a write that hangs shows which step it hangs in: the one after the last line
    private static long logStep(String step, long start) {
        long now = System.currentTimeMillis();
        cashRegisterlogger.info(String.format("Board %s: %s ms", step, now - start));
        return now;
    }

    private void writeJSerialComm(String comPort, Integer baudRate, byte[] line1, byte[] line2) throws IOException {
        long time = System.currentTimeMillis();
        // the first call in a client also loads the library's native code
        com.fazecast.jSerialComm.SerialPort serialPort = com.fazecast.jSerialComm.SerialPort.getCommPort(comPort);
        time = logStep("getCommPort", time);
        try {
            boolean opened = serialPort.openPort();
            time = logStep("openPort " + opened, time);
            // writing to a port that did not open fails silently, and the write would be logged as finished
            if (!opened)
                throw new IOException(String.format("%s not opened: error code %s at %s", comPort, serialPort.getLastErrorCode(), serialPort.getLastErrorLocation()));
            serialPort.setBaudRate(baudRate);
            int written1 = serialPort.writeBytes(line1, line1.length);
            int written2 = serialPort.writeBytes(line2, line2.length);
            time = logStep(String.format("writeBytes %s of %s, %s of %s", written1, line1.length, written2, line2.length), time);
        } finally {
            serialPort.closePort();
            logStep("closePort", time);
        }
    }

    private void writeJssc(String comPort, Integer baudRate, byte[] line1, byte[] line2) throws SerialPortException {
        long time = System.currentTimeMillis();
        SerialPort serialPort = new SerialPort(comPort);
        serialPort.openPort();
        time = logStep("openPort", time);
        serialPort.setParams(baudRate, 8, 1, 0);
        serialPort.writeBytes(line1);
        serialPort.writeBytes(line2);
        time = logStep("writeBytes", time);
        serialPort.closePort();
        logStep("closePort", time);
    }

    private void writePureJavaComm(String comPort, Integer baudRate, byte[] line1, byte[] line2) throws SerialPortException, NoSuchPortException, PortInUseException, UnsupportedCommOperationException, IOException {
        long time = System.currentTimeMillis();
        CommPortIdentifier portIdentifier = CommPortIdentifier.getPortIdentifier(comPort);
        time = logStep("getPortIdentifier", time);

        // занятый порт open ждёт до 2 с и только потом бросает PortInUseException (он перехватывается в writeToPort и пишется в лог)
        CommPort commPort = portIdentifier.open("lsfusion", 2000);
        time = logStep("openPort", time);
        try {
            if (commPort instanceof purejavacomm.SerialPort) {
                purejavacomm.SerialPort serialPort = (purejavacomm.SerialPort) commPort;
                serialPort.setSerialPortParams(baudRate, SerialPort.DATABITS_8, SerialPort.STOPBITS_1, SerialPort.PARITY_NONE);
                try (OutputStream out = serialPort.getOutputStream()) {
                    out.write(line1);
                    out.write(line2);
                }
                time = logStep("write", time);
            } else {
                throw new RuntimeException("it's not SerialPort");
            }
        } finally {
            commPort.close();
            logStep("closePort", time);
        }
    }
}