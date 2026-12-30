/*
 * Copyright (C) 2026 eXo Platform SAS.
 *
 * This is free software; you can redistribute it and/or modify it
 * under the terms of the GNU Lesser General Public License as
 * published by the Free Software Foundation; either version 2.1 of
 * the License, or (at your option) any later version.
 *
 * This software is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public
 * License along with this software; if not, write to the Free
 * Software Foundation, Inc., 51 Franklin St, Fifth Floor, Boston, MA
 * 02110-1301 USA, or see the FSF site: http://www.fsf.org.
 */
package org.exoplatform.skin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.CRC32;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Pins the browser cache of the icon font: its files go through the platform's
 * static resource filter, the one that gives a file its {@code Cache-Control}
 * lifetime, and the compiled stylesheets request them with the checksum of
 * those files, so that a changed font has a new address.
 */
class IconFontCacheTest {

  private static final Path    WEBAPP       = Path.of("src", "main", "webapp");

  private static final Path    FONTS        = WEBAPP.resolve("skin").resolve("fonts");

  private static final Path    COMPILED_CSS = Path.of("target", "eXoSkin", "skin", "css");

  private static final String  ICON_FONT    = "PLF-FONT-ICONS";

  private static final Pattern FONT_ADDRESS = Pattern.compile(ICON_FONT + "\\.(?:eot|svg|ttf|woff)([^'\")#]*)");

  /**
   * Only the icon font is mapped: the other fonts of the skin are requested with an
   * address that doesn't change with their content.
   */
  @Test
  void onlyTheIconFontHasALifetime() throws Exception {
    List<String> patterns = filterPatterns();
    List<Path> files;
    try (Stream<Path> paths = Files.walk(FONTS)) {
      files = paths.filter(Files::isRegularFile).toList();
    }

    int iconFontFiles = 0;
    for (Path file : files) {
      String path = "/" + WEBAPP.relativize(file).toString().replace(File.separatorChar, '/');
      if (file.getFileName().toString().startsWith(ICON_FONT)) {
        iconFontFiles++;
        assertTrue(isMapped(patterns, path), path + " is served without a Cache-Control lifetime");
      } else {
        assertFalse(isMapped(patterns, path), path + " has a lifetime and an address without a version");
      }
    }
    assertEquals(4, iconFontFiles);
  }

  @Test
  void theStylesheetsAskForTheIconFontWithItsChecksum() throws IOException {
    String checksum = iconFontChecksum();
    List<String> queries = new ArrayList<>();
    try (Stream<Path> paths = Files.walk(COMPILED_CSS)) {
      for (Path css : paths.filter(path -> path.toString().endsWith(".css")).toList()) {
        Matcher matcher = FONT_ADDRESS.matcher(Files.readString(css, StandardCharsets.UTF_8));
        while (matcher.find()) {
          queries.add(matcher.group(1));
        }
      }
    }

    assertFalse(queries.isEmpty(), "No compiled stylesheet asks for the icon font");
    for (String query : queries) {
      assertEquals("?v=" + checksum,
                   query,
                   "Every address of the icon font must carry the checksum of its files: write \"" + checksum
                       + "\" in @icon-font-checksum of variables.less and use it in each of them");
    }
  }

  /**
   * The CRC-32 of the icon font's files, read one after the other in the order
   * of their names.
   */
  private static String iconFontChecksum() throws IOException {
    CRC32 checksum = new CRC32();
    try (Stream<Path> paths = Files.list(FONTS)) {
      for (Path file : paths.filter(path -> path.getFileName().toString().startsWith(ICON_FONT)).sorted().toList()) {
        checksum.update(Files.readAllBytes(file));
      }
    }
    return String.format("%08x", checksum.getValue());
  }

  private static List<String> filterPatterns() throws Exception {
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    List<String> patterns = new ArrayList<>();
    File webXml = WEBAPP.resolve("WEB-INF").resolve("web.xml").toFile();
    NodeList mappings = factory.newDocumentBuilder().parse(webXml).getElementsByTagName("filter-mapping");
    for (int i = 0; i < mappings.getLength(); i++) {
      Element mapping = (Element) mappings.item(i);
      if ("ResourceRequestFilter".equals(mapping.getElementsByTagName("filter-name").item(0).getTextContent().trim())) {
        NodeList urlPatterns = mapping.getElementsByTagName("url-pattern");
        for (int j = 0; j < urlPatterns.getLength(); j++) {
          patterns.add(urlPatterns.item(j).getTextContent().trim());
        }
      }
    }
    return patterns;
  }

  /**
   * The URL pattern rules of the Servlet specification: a path prefix, an
   * extension or an exact path.
   */
  private static boolean isMapped(List<String> patterns, String path) {
    return patterns.stream().anyMatch(pattern -> {
      if (pattern.endsWith("/*")) {
        return path.startsWith(pattern.substring(0, pattern.length() - 1));
      } else if (pattern.startsWith("*.")) {
        return path.endsWith(pattern.substring(1));
      }
      return path.equals(pattern);
    });
  }

}
