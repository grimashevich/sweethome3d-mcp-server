package com.sh3d.mcp.command.handler;

import com.eteks.sweethome3d.io.HomeFileRecorder;
import com.eteks.sweethome3d.model.Home;
import com.eteks.sweethome3d.model.Label;
import com.eteks.sweethome3d.model.NotEnoughSpaceRecorderException;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.protocol.Response;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedConstruction;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static com.sh3d.mcp.command.handler.TestFixtures.makeRequest;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Сообщение {@code save_home} о нехватке места называет файл пользователя, а не временный файл, через который
 * идёт сохранение. Долг доп. проверки пакета безопасности (2026-10-22): при нехватке места во временном каталоге
 * (tmpfs) ошибка называла временный {@code .tmp}.
 */
class SaveHomeSpaceMessageSpecTest {

    @TempDir
    Path dir;

    private static HomeAccessor newAccessor() {
        Home home = new Home();
        home.addLabel(new Label("unsaved work", 0, 0));
        home.setName("previous-name");
        home.setModified(true);
        return new HomeAccessor(home, null);
    }

    private static void assertPreviousSaveUnchanged(Path file, byte[] before, HomeAccessor accessor) throws Exception {
        assertArrayEquals(before, Files.readAllBytes(file));
        assertEquals("previous-name", accessor.runOnEDT(() -> accessor.getHome().getName()));
        assertTrue(accessor.runOnEDT(() -> accessor.getHome().isModified()));
    }

    // Запись архива упёрлась в нехватку места. Recorder Sweet Home 3D сообщает об этом так же, как
    // HomeFileRecorder.writeHome версии 7.5: «Not enough disk space to save file <путь, который ему дали>».
    // Пользователь должен увидеть свой файл, а не временный.
    @Test
    void notEnoughSpaceWhileWritingTheArchiveNamesTheUsersFile() throws Exception {
        Path file = Files.write(dir.resolve("target.sh3d"), "previous".getBytes(StandardCharsets.UTF_8));
        byte[] before = Files.readAllBytes(file);
        HomeAccessor accessor = newAccessor();
        List<String> recorderTargets = new ArrayList<>();

        Response response;
        try (MockedConstruction<HomeFileRecorder> recorders = mockConstruction(HomeFileRecorder.class,
                (recorder, context) -> doAnswer(invocation -> {
                    String name = invocation.getArgument(1);
                    recorderTargets.add(name);
                    throw new NotEnoughSpaceRecorderException("Not enough disk space to save file " + name, 4096);
                }).when(recorder).writeHome(any(Home.class), anyString()))) {
            response = new SaveHomeHandler().execute(makeRequest("save_home", "filePath", file.toString()), accessor);
        }

        assertTrue(response.isError(), "the shortage must be reported");
        String message = String.valueOf(response.getMessage());
        assertFalse(recorderTargets.isEmpty(), "precondition: the archive write was attempted");
        assertTrue(message.toLowerCase(Locale.ROOT).contains("space"),
                "the message must still be about disk space: " + message);
        assertTrue(message.contains(file.toString()), "the user's file must be named: " + message);
        for (String target : recorderTargets) {
            if (!target.equals(file.toString())) {
                assertFalse(message.contains(target), "the temporary file must not be named: " + message);
            }
        }
        assertFalse(message.contains(".tmp"), "no temporary file name in the message: " + message);
        assertPreviousSaveUnchanged(file, before, accessor);
    }

    // Страховка: нехватка места у самого файла пользователя тоже называет его файл, не временный.
    @Test
    void notEnoughSpaceAtTheDestinationNamesTheUsersFile() throws Exception {
        Path file = Files.write(dir.resolve("destination.sh3d"), "previous".getBytes(StandardCharsets.UTF_8));
        byte[] before = Files.readAllBytes(file);
        HomeAccessor accessor = newAccessor();
        SaveHomeHandler handler = spy(new SaveHomeHandler());
        doReturn(1L).when(handler).getUsableSpace(any(File.class));

        Response response = handler.execute(makeRequest("save_home", "filePath", file.toString()), accessor);

        assertTrue(response.isError());
        String message = String.valueOf(response.getMessage());
        assertTrue(message.contains("Not enough disk space"), message);
        assertTrue(message.contains(file.toString()), message);
        assertFalse(message.contains(".tmp"), message);
        assertPreviousSaveUnchanged(file, before, accessor);
    }
}
